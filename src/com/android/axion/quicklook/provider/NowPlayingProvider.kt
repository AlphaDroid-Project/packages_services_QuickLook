/*
 * Copyright (C) 2025-2026 AxionOS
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
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.SystemProperties
import android.provider.Settings
import android.util.Log
import com.android.axion.platform.AxPlatformClient
import com.android.axion.quicklook.QuickLookAction
import com.android.axion.quicklook.QuickLookTarget
import com.android.axion.quicklook.R
import com.android.axion.quicklook.util.SettingsHelper

class NowPlayingProvider(context: Context, workerHandler: Handler) :
    QuickLookProvider(context, workerHandler) {

    @Volatile private var currentTarget: QuickLookTarget? = null
    private var holdingSong = false
    private var identifying = false
    private var lastCloudSearchAt = 0L
    private var consecutiveCloudMisses = 0
    private var cloudBackoff = false
    private var cloudAttemptPending = false

    /** ASI's cloud window is ~20s. No result → Unknown song, not Request failed. */
    private val identifyingTimeout = Runnable {
        if (!identifying) return@Runnable
        Log.i(TAG, "cloud search timed out")
        onCloudAttemptMissed()
        endCloudSearch()
    }

    /**
     * ASI drives the indication off its own AOD state machine: it drops a result whenever a
     * recognition fails, expires the replacement on a 10s/70s TTL, and skips the broadcast
     * entirely unless it has seen a SCREEN_ON. None of that matches a session the user armed,
     * so while [sessionArmed] the session owns the chip and ASI only supplies content.
     */
    private val sessionArmed: Boolean
        get() = backgroundSupported && SystemProperties.getBoolean(SESSION_PROP, false)

    private val settingsObserver =
        object : ContentObserver(workerHandler) {
            override fun onChange(selfChange: Boolean) {
                setSessionArmed(isEnabled)
            }
        }

    private val listener = object : AxPlatformClient.Listener() {
        override fun onNowPlayingChanged(action: String, data: Bundle) {
            workerHandler.post { handleData(action, data) }
        }
    }

    override val providerType
        get() = QuickLookTarget.TYPE_NOW_PLAYING

    override val settingsKey
        get() = SettingsHelper.KEY_NOW_PLAYING

    override val priority
        get() = 225

    /** Every song, tap action and album art on this surface originates in ASI. */
    private val recognizerInstalled: Boolean by lazy {
        try {
            context.packageManager.getApplicationInfo(RECOGNIZER_PACKAGE, 0).enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * The software trigger lives in system_server (SoftwareMusicHal). This bool is the
     * per-device validation gate: overlay it true after the session is proven on that
     * hardware. ASI alone still buys on-demand recognition and chip rendering.
     */
    private val backgroundSupported: Boolean by lazy {
        context.resources.getBoolean(
            com.android.internal.R.bool.config_supportsBackgroundMusicRecognition
        )
    }

    override val isEnabled: Boolean
        get() = recognizerInstalled && super.isEnabled

    override fun getTargets(): List<QuickLookTarget> {
        val target = currentTarget
        return if (target == null || !isEnabled) emptyList() else listOf(target)
    }

    override fun start() {
        if (!recognizerInstalled) {
            Log.i(TAG, "$RECOGNIZER_PACKAGE absent, Now Playing unavailable")
            return
        }
        Log.d(TAG, "start: isEnabled=$isEnabled background=$backgroundSupported")
        val client = AxPlatformClient.getInstance()
        client.init(context)
        client.addListener(listener)
        if (backgroundSupported) {
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(SettingsHelper.KEY_NOW_PLAYING),
                false,
                settingsObserver,
            )
            setSessionArmed(isEnabled)
        }
    }

    override fun shutdown() {
        workerHandler.removeCallbacks(identifyingTimeout)
        if (recognizerInstalled && backgroundSupported) {
            context.contentResolver.unregisterContentObserver(settingsObserver)
            setSessionArmed(false)
        }
        AxPlatformClient.getInstance().removeListener(listener)
    }

    /**
     * The mic is only worth running while something can render what it hears, so the session
     * tracks the setting instead of outliving it.
     */
    private fun setSessionArmed(armed: Boolean) {
        if (!backgroundSupported || armed == sessionArmed) return
        try {
            SystemProperties.set(SESSION_PROP, if (armed) "1" else "0")
        } catch (e: RuntimeException) {
            Log.e(TAG, "cannot set $SESSION_PROP", e)
            return
        }
        Log.i(TAG, "session " + if (armed) "armed" else "disarmed")
        resetCloudBackoff()
        if (!armed) clearChip()
    }

    /**
     * The only teardown, and the only caller is [setSessionArmed] turning background
     * recognition off. Nothing else clears the chip: a newer recognition replaces it.
     */
    private fun clearChip() {
        workerHandler.removeCallbacks(identifyingTimeout)
        currentTarget = null
        holdingSong = false
        identifying = false
        notifyUpdate()
    }

    private fun handleData(action: String, data: Bundle) {
        Log.d(TAG, "handleData: action=$action")
        when (action) {
            ACTION_SHOW -> handleShow(data)
            ACTION_EXPAND -> handleExpand(data)
            ACTION_HIDE -> handleHide()
        }
    }

    private fun handleShow(data: Bundle) {
        if (!isEnabled) return

        val version = data.getInt(EXTRA_VERSION, 0)
        if (version != 1) {
            Log.w(TAG, "Unsupported ambient indication version: $version")
            return
        }

        val text = data.getCharSequence(EXTRA_TEXT)
        val songTitle = data.getCharSequence(EXTRA_SONG_TITLE)
        val artistName = data.getCharSequence(EXTRA_ARTIST_NAME)
        val (title, subtitle) = parseTitleArtist(songTitle, artistName, text)
        val openIntent = data.getParcelable(EXTRA_OPEN_INTENT, PendingIntent::class.java)
        val iconOverride = data.getInt(EXTRA_ICON_OVERRIDE, 0)
        Log.d(TAG, "show: icon=$iconOverride holding=$holdingSong identifying=$identifying " +
                "openIntent=${openIntent != null} title='$title'")

        if (isError(title, iconOverride)) {
            Log.w(TAG, "recognition failed icon=$iconOverride title='$title'")
            endCloudSearch()
            return
        }

        if (isCloudMiss(title, iconOverride)) {
            onCloudMiss()
            return
        }

        if (isPromptOrIdentifying(title, iconOverride)) {
            val lower = title.lowercase()
            // ASI re-SHOWs "Identifying song…" while CloudAPI is in flight. Do not
            // restart the 25s timeout or we never reach Unknown / clear.
            if (identifying && lower.startsWith("identifying")) return
            // OPEN_INTENT is ASI's Enhance Now Playing gate.
            if (openIntent != null) {
                if (maybeRunCloudSearch(openIntent)) {
                    beginCloudSearch()
                }
            } else {
                endCloudSearch()
            }
            return
        }

        if (title.isEmpty()) return

        showMatch(
            title = title,
            subtitle = subtitle,
            openIntent = openIntent,
            iconOverride = iconOverride,
            albumArtUri = albumArtUriFrom(data),
            extrasBuilder = {
                putBoolean("np_skip_unlock", data.getBoolean(EXTRA_SKIP_UNLOCK, false))
                data.getString(EXTRA_ICON_DESCRIPTION)?.let {
                    putString(QuickLookTarget.EXTRA_NOW_PLAYING_ICON_DESCRIPTION, it)
                }
                data.getParcelable(EXTRA_FAVORITING_INTENT, PendingIntent::class.java)?.let {
                    putParcelable(QuickLookTarget.EXTRA_NOW_PLAYING_FAVORITING_INTENT, it)
                }
                if (data.getBoolean(EXTRA_USE_EXTENDED, false)) {
                    data.getParcelable(EXTRA_EXPAND_INTENT, PendingIntent::class.java)?.let {
                        putParcelable(QuickLookTarget.EXTRA_NOW_PLAYING_EXPAND_INTENT, it)
                    }
                }
            },
        )
    }

    private fun handleExpand(data: Bundle) {
        if (!isEnabled) return

        val text = data.getCharSequence(EXTRA_TEXT)
        val songTitle = data.getCharSequence(EXTRA_SONG_TITLE)
        val artistName = data.getCharSequence(EXTRA_ARTIST_NAME)
        val (title, subtitle) = parseTitleArtist(songTitle, artistName, text)
        val iconOverride = data.getInt(EXTRA_ICON_OVERRIDE, 0)
        if (title.isEmpty()) return
        if (isError(title, iconOverride) || isPromptOrIdentifying(title, iconOverride)) {
            return
        }
        if (isCloudMiss(title, iconOverride)) {
            onCloudMiss()
            return
        }

        onCloudMatch()
        showMatch(
            title = title,
            subtitle = subtitle,
            openIntent = data.getParcelable(EXTRA_OPEN_INTENT, PendingIntent::class.java),
            iconOverride = iconOverride,
            albumArtUri = albumArtUriFrom(data),
            extrasBuilder = {
                putBoolean(
                    QuickLookTarget.EXTRA_NOW_PLAYING_IS_FAVORITE,
                    data.getBoolean(EXTRA_IS_FAVORITE, false),
                )
                data.getParcelable(EXTRA_FAVORITING_INTENT, PendingIntent::class.java)?.let {
                    putParcelable(QuickLookTarget.EXTRA_NOW_PLAYING_FAVORITING_INTENT, it)
                }
                data.getParcelable(EXTRA_DMP_INTENT, PendingIntent::class.java)?.let {
                    putParcelable(QuickLookTarget.EXTRA_NOW_PLAYING_DMP_INTENT, it)
                }
                data.getString(EXTRA_DMP_PACKAGE_NAME)?.let {
                    putString(QuickLookTarget.EXTRA_NOW_PLAYING_DMP_PACKAGE, it)
                }
            },
        )
    }

    private fun showMatch(
        title: String,
        subtitle: String?,
        openIntent: PendingIntent?,
        iconOverride: Int,
        albumArtUri: String?,
        extrasBuilder: Bundle.() -> Unit,
    ) {
        identifying = false
        holdingSong = true
        val extras =
            Bundle().apply {
                putString(QuickLookTarget.EXTRA_NOW_PLAYING_TITLE, title)
                putString(QuickLookTarget.EXTRA_NOW_PLAYING_ARTIST, subtitle)
                putString(QuickLookTarget.EXTRA_NOW_PLAYING_STATUS, QuickLookTarget.STATUS_MATCH)
                albumArtUri?.let {
                    putString(QuickLookTarget.EXTRA_NOW_PLAYING_ALBUM_ART_URI, it)
                }
                putInt(QuickLookTarget.EXTRA_NOW_PLAYING_ICON_OVERRIDE, iconOverride)
                putBoolean(QuickLookTarget.EXTRA_NOW_PLAYING_IS_RECOGNITION, true)
                extrasBuilder()
            }
        currentTarget =
            QuickLookTarget.Builder("axql_now_playing", QuickLookTarget.TYPE_NOW_PLAYING)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIconResId(R.drawable.ic_music_note)
                .setScore(0.6f)
                .setPrimaryAction(openAction(openIntent))
                .setExtras(extras)
                .build()
        notifyUpdate()
        armIdentifyingTimeout()
    }

    /**
     * A search is state, not content.
     *
     * ASI cannot separate a cloud error from a genuine not-found — both arrive as icon 3 — and
     * says nothing at all when it decides the sound was not music. Any status line we drew from
     * that would be a guess presented as fact, and it would cost the real title and cover that
     * were already on the card. Only a match is drawn; how current it is, the card answers with
     * the time it was heard.
     */
    private fun beginCloudSearch() {
        identifying = true
        armIdentifyingTimeout()
    }

    private fun endCloudSearch() {
        identifying = false
        armIdentifyingTimeout()
    }

    private fun onCloudMiss() {
        onCloudAttemptMissed()
        endCloudSearch()
    }

    /**
     * Cloud misses only. A local UNRECOGNIZED does not count; a local match does not
     * clear backoff. Two consecutive cloud misses space further sends at
     * [CLOUD_BACKOFF_MILLIS] until a cloud hit or the session trigger drops.
     */
    private fun onCloudAttemptMissed() {
        if (!cloudAttemptPending) return
        cloudAttemptPending = false
        consecutiveCloudMisses++
        if (consecutiveCloudMisses >= 2 && !cloudBackoff) {
            cloudBackoff = true
            Log.i(TAG, "cloud backoff after $consecutiveCloudMisses consecutive misses")
        }
    }

    private fun onCloudMatch() {
        cloudAttemptPending = false
        consecutiveCloudMisses = 0
        cloudBackoff = false
    }

    private fun resetCloudBackoff() {
        cloudAttemptPending = false
        consecutiveCloudMisses = 0
        cloudBackoff = false
        lastCloudSearchAt = 0L
    }

    private fun handleHide() {
        // Measured on astonc 2026-08-24: with Enhance Now Playing on, ASI sends no HIDE at
        // all — not for NOT_MUSIC, not for SCREEN_OFF. Kept as an explicit ignore so the
        // action is accounted for rather than silently dropped.
        Log.d(TAG, "hide ignored; only turning the setting off clears the chip")
    }

    /**
     * Identifying is the only state on a clock: ASI answers a cloud search within ~25s or
     * not at all. Nothing else expires, because ASI is silent on both NOT_MUSIC and
     * same-song repeats, so no timer can tell "still playing" from "stopped".
     */
    private fun armIdentifyingTimeout() {
        workerHandler.removeCallbacks(identifyingTimeout)
        if (identifying) {
            workerHandler.postDelayed(identifyingTimeout, IDENTIFYING_TIMEOUT_MS)
        }
    }

    /** ICON 1 / "See what's playing" / "Identifying song…" — local miss or cloud in flight. */
    private fun isPromptOrIdentifying(title: String, iconOverride: Int): Boolean {
        if (iconOverride == ICON_PROMPT) return true
        val lower = title.lowercase()
        return lower == PROMPT_SEE_WHATS_PLAYING || lower.startsWith("identifying")
    }

    /** ICON 3 / unable to identify — cloud finished and found nothing. */
    private fun isCloudMiss(title: String, iconOverride: Int): Boolean {
        if (iconOverride == ICON_UNABLE) return true
        val lower = title.lowercase()
        return lower.startsWith("unable to identify") ||
            lower.contains("not found")
    }

    /** ICON 4 / busy / offline / thrown errors. */
    private fun isError(title: String, iconOverride: Int): Boolean {
        if (iconOverride == ICON_OFFLINE) return true
        val lower = title.lowercase()
        return lower.startsWith("service busy") ||
            lower == "busy" ||
            lower == "request failed" ||
            lower == "no connection" ||
            lower.startsWith("no internet")
    }

    /**
     * Local MUSIC_UNRECOGNIZED only. ASI will not start cloud by itself, and it only accepts the
     * prompt's own OPEN_INTENT: that carries EXTRA_ON_DEMAND_SESSION, and a bare broadcast of
     * either AOD_CLICK or AQA_CLICK is discarded for want of it (measured on astonc 2026-08-23,
     * both delivered, neither acted on). Enhance Now Playing is ASI's consent gate.
     *
     * After two consecutive cloud misses, further sends are spaced by [CLOUD_BACKOFF_MILLIS]
     * until a cloud hit. The 20 s same-cycle brake is gone: consecutive prompts are already
     * one poll apart. Returns true only when the PI was sent, so Identifying is not shown
     * for a suppressed prompt.
     */
    private fun maybeRunCloudSearch(openIntent: PendingIntent?): Boolean {
        if (openIntent == null) {
            Log.w(TAG, "Prompt carried no OPEN_INTENT, cannot escalate")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (cloudBackoff && now - lastCloudSearchAt < CLOUD_BACKOFF_MILLIS) {
            Log.d(TAG, "Cloud search suppressed, backoff")
            return false
        }
        try {
            openIntent.send()
            lastCloudSearchAt = now
            cloudAttemptPending = true
            Log.i(TAG, "Escalated to cloud search")
            return true
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "On-demand prompt intent cancelled", e)
            return false
        }
    }

    /**
     * ASI SHOW is a combined `Title • Artist` string. Structured extras are usually
     * absent; split the bullet so the island and art lookup get a real artist.
     */
    private fun parseTitleArtist(
        songTitle: CharSequence?,
        artistName: CharSequence?,
        text: CharSequence?,
    ): Pair<String, String?> {
        val structuredTitle = songTitle?.toString()?.trim().orEmpty()
        val structuredArtist = artistName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (structuredTitle.isNotEmpty()) return structuredTitle to structuredArtist
        val combined = text?.toString()?.trim().orEmpty()
        if (combined.isEmpty()) return "" to null
        val sep = " • "
        val idx = combined.indexOf(sep)
        if (idx > 0) {
            val title = combined.substring(0, idx).trim()
            val artist = combined.substring(idx + sep.length).trim()
            return title to artist.takeIf { it.isNotEmpty() }
        }
        return combined to null
    }

    private fun albumArtUriFrom(data: Bundle): String? {
        val asString = data.getString(EXTRA_ALBUM_ART_URI)?.trim()
        if (!asString.isNullOrEmpty()) return asString
        return data.getParcelable(EXTRA_ALBUM_ART_URI, android.net.Uri::class.java)?.toString()
    }

    private fun openAction(openIntent: PendingIntent?): QuickLookAction? {
        val pi = openIntent ?: return null
        return QuickLookAction.Builder("now_playing_action")
            .setLabel("Open")
            .setPendingIntent(pi)
            .build()
    }

    companion object {
        private const val TAG = "NowPlayingProvider"

        private const val ACTION_SHOW =
            "com.google.android.ambientindication.action.AMBIENT_INDICATION_SHOW"
        private const val ACTION_HIDE =
            "com.google.android.ambientindication.action.AMBIENT_INDICATION_HIDE"
        private const val ACTION_EXPAND =
            "com.google.android.ambientindication.action.AMBIENT_INDICATION_EXPAND"

        private const val EXTRA_VERSION =
            "com.google.android.ambientindication.extra.VERSION"
        private const val EXTRA_TEXT =
            "com.google.android.ambientindication.extra.TEXT"
        private const val EXTRA_SONG_TITLE =
            "com.google.android.ambientindication.extra.SONG_TITLE"
        private const val EXTRA_ARTIST_NAME =
            "com.google.android.ambientindication.extra.ARTIST_NAME"
        private const val EXTRA_OPEN_INTENT =
            "com.google.android.ambientindication.extra.OPEN_INTENT"
        private const val EXTRA_FAVORITING_INTENT =
            "com.google.android.ambientindication.extra.FAVORITING_INTENT"
        private const val EXTRA_SKIP_UNLOCK =
            "com.google.android.ambientindication.extra.SKIP_UNLOCK"
        private const val EXTRA_ICON_OVERRIDE =
            "com.google.android.ambientindication.extra.ICON_OVERRIDE"
        private const val EXTRA_ICON_DESCRIPTION =
            "com.google.android.ambientindication.extra.ICON_DESCRIPTION"
        private const val EXTRA_USE_EXTENDED =
            "com.google.android.ambientindication.extra.USE_EXTENDED_INTERACTION"
        private const val EXTRA_EXPAND_INTENT =
            "com.google.android.ambientindication.extra.EXPAND_INTENT"
        private const val EXTRA_ALBUM_ART_URI =
            "com.google.android.ambientindication.extra.ALBUM_ART_URI"
        private const val EXTRA_DMP_INTENT =
            "com.google.android.ambientindication.extra.DMP_INTENT"
        private const val EXTRA_DMP_PACKAGE_NAME =
            "com.google.android.ambientindication.extra.DMP_PACKAGE_NAME"
        private const val EXTRA_IS_FAVORITE =
            "com.google.android.ambientindication.extra.IS_FAVORITE"

        /** Gate SoftwareMusicHal polls on; this provider owns its value. */
        private const val SESSION_PROP = "sys.now_playing.enabled"

        /**
         * After two consecutive cloud misses, space further cloud sends by this much until
         * a cloud hit or [SESSION_PROP] disarms. Not a same-cycle brake — the poll is 30 s.
         */
        private const val CLOUD_BACKOFF_MILLIS = 90_000L

        /** ASI cloud search is 16s audio + 4s slack. */
        private const val IDENTIFYING_TIMEOUT_MS = 25_000L

        /** [MusicAodManager] ICON_OVERRIDE: 0/8 match, 1 prompt or searching, 3 fail, 4 offline. */
        private const val ICON_PROMPT = 1
        private const val ICON_UNABLE = 3
        private const val ICON_OFFLINE = 4

        private const val PROMPT_SEE_WHATS_PLAYING = "see what's playing"

        private const val RECOGNIZER_PACKAGE = "com.google.android.as"
    }
}
