package com.aman.lumora.agent

import android.content.Context

/**
 * Lumora's settings for AI agents (Settings > AI agents). Everything is off by default.
 * Agents only ever see ordinary phone media: never Private Space, Hidden Space or hidden albums.
 */
class AgentPrefs(context: Context) {
    private val p = context.getSharedPreferences("lumora_agents", Context.MODE_PRIVATE)

    /** Main switch: agent apps may use Lumora's tools at all. */
    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    /** Lumora records events (on this day, screenshots piling up) for agent apps. */
    var events: Boolean
        get() = p.getBoolean("events", false)
        set(v) = p.edit().putBoolean("events", v).apply()

    /** Agents may search the words in photos. Lumora reads them on the phone and keeps them in its own files. */
    var readText: Boolean
        get() = p.getBoolean("read_text", false)
        set(v) = p.edit().putBoolean("read_text", v).apply()

    /** Agents may use where photos were taken (needs Android's photo location permission). */
    var places: Boolean
        get() = p.getBoolean("places", false)
        set(v) = p.edit().putBoolean("places", v).apply()

    /**
     * Agents may get a transcript of what is said in a video, made on the phone by Android's on-device speech
     * recognizer (Android 13+). The sound never leaves the phone.
     */
    var transcripts: Boolean
        get() = p.getBoolean("transcripts", false)
        set(v) = p.edit().putBoolean("transcripts", v).apply()

    /** Agents may change the wallpaper. */
    var wallpaper: Boolean
        get() = p.getBoolean("wallpaper", false)
        set(v) = p.edit().putBoolean("wallpaper", v).apply()
}
