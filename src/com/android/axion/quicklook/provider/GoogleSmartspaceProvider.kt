/*
 * Copyright (C) 2025 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.quicklook.provider

import android.app.PendingIntent
import android.app.smartspace.SmartspaceAction
import android.app.smartspace.SmartspaceConfig
import android.app.smartspace.SmartspaceManager
import android.app.smartspace.SmartspaceSession
import android.app.smartspace.SmartspaceTarget
import android.app.smartspace.uitemplatedata.HeadToHeadTemplateData
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import com.android.axion.quicklook.QuickLookAction
import com.android.axion.quicklook.QuickLookTarget
import com.android.axion.quicklook.SportsShape
import com.android.axion.quicklook.util.SettingsHelper
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor

class GoogleSmartspaceProvider(context: Context, workerHandler: Handler) :
    QuickLookProvider(context, workerHandler) {

    private var session: SmartspaceSession? = null
    @Volatile private var currentTargets: List<QuickLookTarget> = emptyList()

    private val listener =
        SmartspaceSession.OnTargetsAvailableListener { targets -> onTargetsAvailable(targets) }

    override val providerType
        get() = QuickLookTarget.TYPE_GOOGLE_SMARTSPACE

    override val settingsKey
        get() = SettingsHelper.KEY_GOOGLE_SMARTSPACE

    override val priority
        get() = 50

    override fun getTargets(): List<QuickLookTarget> =
        if (!isEnabled) emptyList() else ArrayList(currentTargets)

    override fun start() {
        Log.d(TAG, "start: isEnabled=$isEnabled")

        // Observe weather provider changes to re-process cached targets
        val sourceObserver =
            object : android.database.ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    Log.d(TAG, "weather provider changed, re-requesting smartspace update")
                    session?.requestSmartspaceUpdate()
                }
            }
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(SettingsHelper.KEY_WEATHER_PROVIDER),
            false,
            sourceObserver,
        )

        if (!isEnabled) return

        val manager = context.getSystemService(SmartspaceManager::class.java)
        if (manager == null) {
            Log.w(TAG, "SmartspaceManager not available")
            return
        }

        try {
            val config =
                SmartspaceConfig.Builder(context, UI_SURFACE).setSmartspaceTargetCount(10).build()
            session = manager.createSmartspaceSession(config)
            session!!.addOnTargetsAvailableListener(Executor { workerHandler.post(it) }, listener)
            session!!.requestSmartspaceUpdate()
            Log.d(TAG, "Session created and update requested")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create SmartSpace session", e)
        }
    }

    override fun shutdown() {
        session?.let {
            try {
                it.removeOnTargetsAvailableListener(listener)
                it.close()
            } catch (_: Exception) {}
            session = null
        }
    }

    private fun getWeatherProvider(): Int =
        Settings.Secure.getInt(
            context.contentResolver,
            SettingsHelper.KEY_WEATHER_PROVIDER,
            SettingsHelper.WEATHER_PROVIDER_OMNIJAWS,
        )

    private fun onTargetsAvailable(smartTargets: List<SmartspaceTarget>) {
        Log.d(TAG, "onTargetsAvailable: ${smartTargets.size} targets, isEnabled=$isEnabled")
        for (st in smartTargets) {
            Log.d(TAG, "  target: id=${st.smartspaceTargetId} featureType=${st.featureType}" +
                " header=${st.headerAction?.title} component=${st.componentName}")
        }
        if (!isEnabled) {
            currentTargets = emptyList()
            notifyUpdate()
            return
        }

        currentTargets =
            smartTargets.mapNotNull { st ->
                try {
                    val result = convertTarget(st)
                    if (result == null) {
                        Log.d(TAG, "  convertTarget returned null for ${st.smartspaceTargetId}")
                    } else {
                        Log.d(TAG, "  converted: id=${result.id} type=${result.targetType}" +
                            " title=${result.title}")
                    }
                    result
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to convert SmartSpace target: ${st.smartspaceTargetId}", e)
                    null
                }
            }
        Log.d(TAG, "onTargetsAvailable: ${currentTargets.size} converted targets")
        notifyUpdate()
    }

    private fun getEffectiveFeatureType(st: SmartspaceTarget): Int {
        val actionChips = st.actionChips
        val featureType = st.featureType
        if (actionChips.isNullOrEmpty()) return featureType
        return if (featureType == FEATURE_SHOPPING_LIST && actionChips.size == 1) {
            FEATURE_COMBINATION_AT_STORE
        } else {
            FEATURE_COMBINATION
        }
    }

    private fun convertTarget(st: SmartspaceTarget): QuickLookTarget? {
        if (st.featureType == FEATURE_MEDIA) return null
        if (st.featureType == FEATURE_MEDIA_INTERNAL) return null

        if (st.featureType == FEATURE_WEATHER) {
            // Only convert Google weather when the user has selected Google as the weather
            // provider. When OmniJaws is selected, WeatherProvider handles weather with the
            // user's chosen icon pack.
            if (getWeatherProvider() != SettingsHelper.WEATHER_PROVIDER_GOOGLE) return null
            return convertWeatherTarget(st)
        }

        // The head-to-head template is not evidence of a match: Google draws athlete stats and
        // matchup previews on it too. Only the feature type says this is a scoreboard, and a
        // card we cannot read as one still renders as an ordinary Smartspace card.
        if (st.featureType == FEATURE_SPORTS) {
            val h2h = try {
                st.templateData as? HeadToHeadTemplateData
            } catch (_: Exception) {
                null
            }
            val sports =
                if (h2h != null) convertHeadToHeadTarget(st, h2h) else convertSportsTarget(st)
            if (sports != null) return sports
        }

        val header = st.headerAction
        val base = st.baseAction
        val actionChips = st.actionChips
        val iconGrid = st.iconGrid

        var title: String? = header?.title?.toString()
        var subtitle: String? = header?.subtitle?.toString()

        if (TextUtils.isEmpty(title)) {
            title = base?.title?.toString()
        }
        if (TextUtils.isEmpty(subtitle)) {
            subtitle = base?.subtitle?.toString()
        }

        val hasActionChips = !actionChips.isNullOrEmpty()
        val hasIconGrid = !iconGrid.isNullOrEmpty()
        val hasTemplateData = try { st.templateData != null } catch (_: Exception) { false }

        if (TextUtils.isEmpty(title) && TextUtils.isEmpty(subtitle) &&
            !hasActionChips && !hasIconGrid && !hasTemplateData) {
            return null
        }

        val primaryAction = buildAction(st, base, header)
        val effectiveFeatureType = getEffectiveFeatureType(st)

        val extras =
            Bundle().apply {
                putInt(QuickLookTarget.EXTRA_SMARTSPACE_FEATURE_TYPE, st.featureType)
                putInt(QuickLookTarget.EXTRA_SMARTSPACE_EFFECTIVE_FEATURE_TYPE, effectiveFeatureType)
                putString(
                    QuickLookTarget.EXTRA_SMARTSPACE_COMPONENT,
                    st.componentName?.flattenToShortString(),
                )
                putBoolean(QuickLookTarget.EXTRA_SMARTSPACE_SENSITIVE, st.isSensitive)

                header?.extras?.let { putBundle("smartspace_header_extras", it) }
                base?.extras?.let { putBundle("smartspace_base_extras", it) }

                if (hasActionChips) {
                    serializeActionChips(this, actionChips!!)
                }

                if (hasIconGrid) {
                    serializeIconGrid(this, iconGrid!!)
                }

                if (hasTemplateData) {
                    putBoolean(QuickLookTarget.EXTRA_SMARTSPACE_HAS_TEMPLATE_DATA, true)
                }
            }

        val iconBytes = header?.icon?.let { iconToBytes(it) }

        return QuickLookTarget.Builder(
                "axql_gss_${st.smartspaceTargetId}",
                QuickLookTarget.TYPE_GOOGLE_SMARTSPACE,
            )
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconBytes(iconBytes)
            .setScore(st.score)
            .setCreationTime(st.creationTimeMillis)
            .setExpiryTime(st.expiryTimeMillis)
            .setPrimaryAction(primaryAction)
            .setExtras(extras)
            .build()
    }

    private fun convertWeatherTarget(st: SmartspaceTarget): QuickLookTarget? {
        val header = st.headerAction ?: return null
        val title = header.title?.toString() ?: return null
        val rawCondition = header.subtitle?.toString() ?: ""

        Log.i(TAG, "convertWeatherTarget: title=$title subtitle=$rawCondition" +
            " icon=${header.icon != null}" +
            " pendingIntent=${header.pendingIntent != null}" +
            " intent=${header.intent != null}")

        val temp = title.replace(Regex("[^\\d.-]"), "")
        if (temp.isEmpty()) return null

        // Keep the condition text from Google if it's actually a condition description.
        // Google often returns the temperature again as subtitle (with or without unit) —
        // detect that by checking if the subtitle is purely numeric/degree/unit characters.
        val stripped = rawCondition.trim().replace(Regex("[\\d°.,\\s CFcf-]"), "")
        val condition = if (stripped.isEmpty()) "" else rawCondition.trim()

        val extras =
            Bundle().apply {
                putString(QuickLookTarget.EXTRA_WEATHER_TEMP, temp)
                putString(QuickLookTarget.EXTRA_WEATHER_CONDITION, condition)
                putLong(QuickLookTarget.EXTRA_WEATHER_TIMESTAMP, System.currentTimeMillis())
            }

        Log.i(TAG, "convertWeatherTarget: temp=$temp condition=$condition")

        return QuickLookTarget.Builder("axql_gss_weather", QuickLookTarget.TYPE_WEATHER)
            .setTitle(title)
            .setSubtitle(condition)
            .setIconBytes(header.icon?.let { iconToBytes(it) })
            .setScore(st.score)
            .setCreationTime(st.creationTimeMillis)
            .setExpiryTime(st.expiryTimeMillis)
            .setExtras(extras)
            .build()
    }

    private fun convertSportsTarget(st: SmartspaceTarget): QuickLookTarget? {
        val header = st.headerAction
        val base = st.baseAction
        val headerExtras = try {
            header?.extras
        } catch (_: Exception) { null }
        val baseExtras = try {
            base?.extras
        } catch (_: Exception) { null }

        val extras = Bundle().apply {
            headerExtras?.let { he ->
                safeGetString(he, "matchTimeSummary")?.let {
                    putString(QuickLookTarget.EXTRA_SPORTS_STATUS_DETAIL, it)
                }
                // Competitor names: try header first (most structured source)
                safeGetString(he, "firstCompetitorName")?.takeIf(SportsShape::isLikelyTeamName)?.let {
                    putString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME, it)
                }
                safeGetString(he, "secondCompetitorName")?.takeIf(SportsShape::isLikelyTeamName)?.let {
                    putString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME, it)
                }
                safeGetString(he, "firstCompetitorScore")?.takeIf(SportsShape::isPlausibleScore)?.let {
                    putString(QuickLookTarget.EXTRA_SPORTS_SCORE1, it)
                }
                safeGetString(he, "secondCompetitorScore")?.takeIf(SportsShape::isPlausibleScore)?.let {
                    putString(QuickLookTarget.EXTRA_SPORTS_SCORE2, it)
                }
                safeGetBitmap(he, "firstCompetitorLogo")?.let { bmp ->
                    bitmapToBytes(bmp)?.let { putByteArray(QuickLookTarget.EXTRA_SPORTS_TEAM1_ICON, it) }
                }
                safeGetBitmap(he, "secondCompetitorLogo")?.let { bmp ->
                    bitmapToBytes(bmp)?.let { putByteArray(QuickLookTarget.EXTRA_SPORTS_TEAM2_ICON, it) }
                }
            }
            baseExtras?.let { be ->
                if (!containsKey(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME)) {
                    safeGetString(be, "firstCompetitorName")?.takeIf(SportsShape::isLikelyTeamName)?.let {
                        putString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME, it)
                    }
                }
                if (!containsKey(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME)) {
                    safeGetString(be, "secondCompetitorName")?.takeIf(SportsShape::isLikelyTeamName)?.let {
                        putString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME, it)
                    }
                }
                if (!containsKey(QuickLookTarget.EXTRA_SPORTS_SCORE1)) {
                    safeGetString(be, "firstCompetitorScore")?.takeIf(SportsShape::isPlausibleScore)?.let {
                        putString(QuickLookTarget.EXTRA_SPORTS_SCORE1, it)
                    }
                }
                if (!containsKey(QuickLookTarget.EXTRA_SPORTS_SCORE2)) {
                    safeGetString(be, "secondCompetitorScore")?.takeIf(SportsShape::isPlausibleScore)?.let {
                        putString(QuickLookTarget.EXTRA_SPORTS_SCORE2, it)
                    }
                }
            }
        }

        val title = header?.title?.toString() ?: base?.title?.toString()
        val subtitle = header?.subtitle?.toString() ?: base?.subtitle?.toString()
        if (title.isNullOrEmpty() &&
            !extras.containsKey(QuickLookTarget.EXTRA_SPORTS_SCORE1)) return null

        parseTitleForTeams(title, extras)

        // Only emit TYPE_SPORTS when we have something recognisable as a scoreboard.
        // Without this guard a stats-only card ("54 min, 2 shots …") or athlete matchup
        // would be split down the middle into two bogus "team" columns on the UI side.
        if (!isPlausibleSportsTarget(extras)) return null

        return QuickLookTarget.Builder(
                "axql_gss_sports_${st.smartspaceTargetId}",
                QuickLookTarget.TYPE_SPORTS,
            )
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconBytes(header?.icon?.let { iconToBytes(it) })
            .setScore(st.score)
            .setCreationTime(st.creationTimeMillis)
            .setExpiryTime(st.expiryTimeMillis)
            .setPrimaryAction(buildAction(st, base, header))
            .setExtras(extras)
            .build()
    }

    private fun convertHeadToHeadTarget(
        st: SmartspaceTarget,
        h2h: HeadToHeadTemplateData,
    ): QuickLookTarget? {
        val title = h2h.headToHeadTitle?.text?.toString()
            ?: st.headerAction?.title?.toString()
        val team1Text = h2h.headToHeadFirstCompetitorText?.text?.toString() ?: ""
        val team2Text = h2h.headToHeadSecondCompetitorText?.text?.toString() ?: ""

        val extras = Bundle().apply {
            putString(QuickLookTarget.EXTRA_SPORTS_STATUS_DETAIL, title ?: "")
            h2h.headToHeadFirstCompetitorIcon?.icon?.let { icon ->
                iconToBytes(icon)?.let { putByteArray(QuickLookTarget.EXTRA_SPORTS_TEAM1_ICON, it) }
            }
            h2h.headToHeadSecondCompetitorIcon?.icon?.let { icon ->
                iconToBytes(icon)?.let { putByteArray(QuickLookTarget.EXTRA_SPORTS_TEAM2_ICON, it) }
            }
            parseCompetitorText(team1Text, team2Text, this)
        }

        // The H2H template is used for scoreboards, player matchup previews and live stats
        // snapshots. Only the first one fits our scoreboard UI. Require both a score AND
        // recognisable team names on both sides — otherwise fall through to the generic
        // Smartspace renderer below, which is strictly better than two columns of garbage.
        val isScoreboard =
            extras.containsKey(QuickLookTarget.EXTRA_SPORTS_SCORE1) &&
            extras.containsKey(QuickLookTarget.EXTRA_SPORTS_SCORE2) &&
            SportsShape.isLikelyTeamName(extras.getString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME)) &&
            SportsShape.isLikelyTeamName(extras.getString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME)) &&
            SportsShape.isPlausibleScore(extras.getString(QuickLookTarget.EXTRA_SPORTS_SCORE1)) &&
            SportsShape.isPlausibleScore(extras.getString(QuickLookTarget.EXTRA_SPORTS_SCORE2))

        if (!isScoreboard) return null

        val header = st.headerAction
        val base = st.baseAction

        return QuickLookTarget.Builder(
                "axql_gss_sports_${st.smartspaceTargetId}",
                QuickLookTarget.TYPE_SPORTS,
            )
            .setTitle(title)
            .setSubtitle(header?.subtitle?.toString() ?: base?.subtitle?.toString())
            .setIconBytes(header?.icon?.let { iconToBytes(it) })
            .setScore(st.score)
            .setCreationTime(st.creationTimeMillis)
            .setExpiryTime(st.expiryTimeMillis)
            .setPrimaryAction(buildAction(st, base, header))
            .setExtras(extras)
            .build()
    }

    private fun parseCompetitorText(team1: String, team2: String, extras: Bundle) {
        // Name part must be purely letters/punctuation (no digits) and reasonable length.
        // Score part must be 1–3 digits (football/basketball/tennis/hockey all fit).
        // This rejects "54 min, 2 shots, 0 goals" which the old regex split into a fake
        // score 0 with "54 min, 2 shots, " as the "team".
        //
        // The no-digit rule here is narrower than [SportsShape.isLikelyTeamName], which does
        // allow them, and deliberately so: this regex has to find the boundary between a name
        // and a score inside one string, where a trailing number is genuinely ambiguous —
        // "Schalke 04" would parse as Schalke scoring 4. Failing to split costs a scoreboard
        // that renders as a generic card; splitting wrongly invents a score. Where names and
        // scores arrive in separate fields, digits in names are unambiguous and allowed.
        val scoreRegex =
            Regex("""^([A-Za-zÀ-ÿ.'& ]{2,40})\s+(\d{1,3})\s*$""")
        val m1 = scoreRegex.find(team1.trim())
        val m2 = scoreRegex.find(team2.trim())
        if (m1 != null && m2 != null &&
            SportsShape.isLikelyTeamName(m1.groupValues[1]) &&
            SportsShape.isLikelyTeamName(m2.groupValues[1])) {
            extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME, m1.groupValues[1].trim())
            extras.putString(QuickLookTarget.EXTRA_SPORTS_SCORE1, m1.groupValues[2])
            extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME, m2.groupValues[1].trim())
            extras.putString(QuickLookTarget.EXTRA_SPORTS_SCORE2, m2.groupValues[2])
        } else {
            extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME, team1.trim())
            extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME, team2.trim())
            // Intentionally do NOT put SCORE1 / SCORE2 here. Without a clean score-style
            // parse there is no reliable score, and callers use the absence of those keys
            // to decide that this is not a scoreboard.
        }
    }

    private fun parseTitleForTeams(title: String?, extras: Bundle) {
        if (title.isNullOrEmpty()) return
        if (extras.containsKey(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME) &&
            extras.containsKey(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME)) return
        val vsMatch =
            Regex("""(.+?)\s+(?:vs\.?|v\.?)\s+(.+)""", RegexOption.IGNORE_CASE).find(title)
        if (vsMatch != null) {
            val t1 = vsMatch.groupValues[1].trim()
            val t2 = vsMatch.groupValues[2].trim()
            if (SportsShape.isLikelyTeamName(t1) && SportsShape.isLikelyTeamName(t2)) {
                extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME, t1)
                extras.putString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME, t2)
            }
        }
    }

    /**
     * Final gate before emitting TYPE_SPORTS. Anything that is not scoreboard-shaped is
     * rejected here so `convertTarget` falls through to the generic Smartspace path — a
     * live-stats snapshot has no business in a score/team-column layout.
     *
     * The rule itself lives in [SportsShape], shared with SystemUI, which asks the same
     * question about events that reach it by the notification route instead.
     */
    private fun isPlausibleSportsTarget(extras: Bundle): Boolean =
        SportsShape.isScoreboard(
            extras.getString(QuickLookTarget.EXTRA_SPORTS_TEAM1_NAME),
            extras.getString(QuickLookTarget.EXTRA_SPORTS_TEAM2_NAME),
            extras.getString(QuickLookTarget.EXTRA_SPORTS_SCORE1),
            extras.getString(QuickLookTarget.EXTRA_SPORTS_SCORE2),
        )

    private fun safeGetString(bundle: Bundle, key: String): String? {
        return try {
            bundle.getString(key)
        } catch (_: Exception) { null }
    }

    private fun safeGetBitmap(bundle: Bundle, key: String): Bitmap? {
        return try {
            bundle.getParcelable(key, Bitmap::class.java)
        } catch (_: Exception) { null }
    }

    private fun serializeActionChips(bundle: Bundle, chips: List<SmartspaceAction>) {
        bundle.putInt(QuickLookTarget.EXTRA_SMARTSPACE_ACTION_CHIPS_COUNT, chips.size)
        for (i in chips.indices) {
            val chip = chips[i]
            val prefix = "${QuickLookTarget.EXTRA_SMARTSPACE_ACTION_CHIP_PREFIX}${i}_"
            val chipBundle = Bundle().apply {
                chip.title?.toString()?.let { putString("title", it) }
                chip.subtitle?.toString()?.let { putString("subtitle", it) }
                chip.contentDescription?.toString()?.let { putString("content_description", it) }
                chip.icon?.let { icon ->
                    iconToBytes(icon)?.let { putByteArray("icon_bytes", it) }
                }
                chip.pendingIntent?.let { putParcelable("pending_intent", it) }
                chip.intent?.let { putParcelable("intent", it) }
                chip.extras?.let { putBundle("extras", sanitizeExtras(it)) }
            }
            bundle.putBundle("${prefix}data", chipBundle)
        }
    }

    private fun serializeIconGrid(bundle: Bundle, grid: List<SmartspaceAction>) {
        bundle.putInt(QuickLookTarget.EXTRA_SMARTSPACE_ICON_GRID_COUNT, grid.size)
        for (i in grid.indices) {
            val item = grid[i]
            val prefix = "${QuickLookTarget.EXTRA_SMARTSPACE_ICON_GRID_PREFIX}${i}_"
            val gridBundle = Bundle().apply {
                item.title?.toString()?.let { putString("title", it) }
                item.subtitle?.toString()?.let { putString("subtitle", it) }
                item.contentDescription?.toString()?.let { putString("content_description", it) }
                item.icon?.let { icon ->
                    iconToBytes(icon)?.let { putByteArray("icon_bytes", it) }
                }
                item.pendingIntent?.let { putParcelable("pending_intent", it) }
                item.intent?.let { putParcelable("intent", it) }
                item.extras?.let { putBundle("extras", sanitizeExtras(it)) }
            }
            bundle.putBundle("${prefix}data", gridBundle)
        }
    }

    private fun sanitizeExtras(source: Bundle): Bundle {
        val result = Bundle()
        try {
            source.classLoader = javaClass.classLoader
        } catch (_: Exception) {}
        val keys = try {
            source.keySet()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unparcel extras, forwarding raw bundle", e)
            return source
        }
        for (key in keys) {
            try {
                when (val value = source.get(key)) {
                    is Bitmap ->
                        bitmapToBytes(value)?.let { result.putByteArray("${key}_bytes", it) }
                    is String -> result.putString(key, value)
                    is Int -> result.putInt(key, value)
                    is Long -> result.putLong(key, value)
                    is Float -> result.putFloat(key, value)
                    is Double -> result.putDouble(key, value)
                    is Boolean -> result.putBoolean(key, value)
                    is Bundle -> result.putBundle(key, sanitizeExtras(value))
                    is ByteArray -> result.putByteArray(key, value)
                    is IntArray -> result.putIntArray(key, value)
                    is android.os.Parcelable -> result.putParcelable(key, value)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to sanitize extra key: $key", e)
            }
        }
        return result
    }

    private fun buildAction(
        st: SmartspaceTarget,
        base: SmartspaceAction?,
        header: SmartspaceAction?,
    ): QuickLookAction? {
        var source = base ?: header ?: return null

        if (source.pendingIntent == null && source.intent == null) {
            source = if (source === base && header != null) header else return null
            if (source.pendingIntent == null && source.intent == null) return null
        }

        val builder = QuickLookAction.Builder("gss_action_${st.smartspaceTargetId}")
        source.title?.toString()?.let { builder.setLabel(it) }

        if (source.pendingIntent != null) {
            builder.setPendingIntent(source.pendingIntent)
            source.intent?.let { builder.setIntent(it) }
        } else if (source.intent != null) {
            val pi = PendingIntent.getActivity(
                context, st.smartspaceTargetId.hashCode(), source.intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setPendingIntent(pi)
            builder.setIntent(source.intent)
        }

        return builder.build()
    }

    private fun iconToBytes(icon: Icon): ByteArray? {
        return try {
            val drawable = icon.loadDrawable(context) ?: return null
            val bitmap = drawable.toBitmap()
            val bytes = bitmapToBytes(bitmap)
            bitmap.recycle()
            bytes
        } catch (e: Exception) {
            Log.w(TAG, "Failed to convert icon to bytes", e)
            null
        }
    }

    private fun bitmapToBytes(bitmap: Bitmap): ByteArray? {
        return try {
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            stream.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to compress bitmap", e)
            null
        }
    }

    companion object {
        private const val TAG = "GoogleSmartspaceProv"
        private const val UI_SURFACE = "lockscreen"
        private const val FEATURE_WEATHER = 1
        private const val FEATURE_SPORTS = 9
        private const val FEATURE_SHOPPING_LIST = 13
        private const val FEATURE_MEDIA = 15
        private const val FEATURE_MEDIA_INTERNAL = 34
        private const val FEATURE_COMBINATION = -1
        private const val FEATURE_COMBINATION_AT_STORE = -2
    }
}
