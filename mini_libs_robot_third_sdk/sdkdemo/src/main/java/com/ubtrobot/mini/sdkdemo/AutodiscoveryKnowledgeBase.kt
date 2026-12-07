package com.ubtrobot.mini.sdkdemo

import android.content.Context
import org.json.JSONObject
import java.io.File

data class KbEntry(
    val id: String,
    val title: String,
    val keywords: List<String>,
    val answer: String,
    val audioFile: String,
    val expression: String,
    val gesture: String
)

data class KbMatch(
    val entry: KbEntry,
    val score: Int
)

/**
 * Loads the Autodiscovery & ESA TMNT JSON knowledgebase from assets (`kb/autodiscovery_esa_kb.json`),
 * matches English visitor questions by keyword/phrase scoring, and extracts bundled audio clips
 * to world-readable app storage for `VoicePool.playLocalTTs` / `MediaPlayer`.
 */
class AutodiscoveryKnowledgeBase(private val context: Context) {

    private val entries: List<KbEntry>
    private val byId: Map<String, KbEntry>

    init {
        val raw = context.assets.open("kb/autodiscovery_esa_kb.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val root = JSONObject(raw)
        val arr = root.getJSONArray("entries")
        val list = ArrayList<KbEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val kwArr = obj.optJSONArray("keywords")
            val keywords = ArrayList<String>(kwArr?.length() ?: 0)
            if (kwArr != null) {
                for (k in 0 until kwArr.length()) {
                    keywords.add(kwArr.getString(k).lowercase())
                }
            }
            list.add(
                KbEntry(
                    id = obj.getString("id"),
                    title = obj.getString("title"),
                    keywords = keywords,
                    answer = obj.getString("answer"),
                    audioFile = obj.getString("audioFile"),
                    expression = obj.optString("expression", "emo_007"),
                    gesture = obj.optString("gesture", "nod")
                )
            )
        }
        entries = list
        byId = list.associateBy { it.id }
    }

    fun getById(id: String): KbEntry? = byId[id]

    fun listEntries(): List<KbEntry> = entries

    fun answer(question: String): KbMatch {
        val normalized = normalize(question)
        val tokens = normalized.split(" ").filter { it.length >= 2 }.toSet()

        var bestEntry: KbEntry? = null
        var bestScore = 0

        for (entry in entries) {
            if (entry.id == "fallback") continue
            var score = 0
            for (kw in entry.keywords) {
                val normKw = normalize(kw)
                if (normKw.isEmpty()) continue
                if (normalized.contains(normKw)) {
                    score += if (normKw.contains(" ")) 8 else 5
                } else {
                    val kwTokens = normKw.split(" ").filter { it.length >= 3 }
                    for (kt in kwTokens) {
                        if (tokens.contains(kt)) score += 2
                    }
                }
            }
            val titleTokens = normalize(entry.title).split(" ").filter { it.length >= 3 }
            for (tt in titleTokens) {
                if (tokens.contains(tt)) score += 2
            }
            val ansTokens = normalize(entry.answer).split(" ").filter { it.length >= 4 }.toSet()
            for (tok in tokens) {
                if (ansTokens.contains(tok)) score += 1
            }

            if (score > bestScore) {
                bestScore = score
                bestEntry = entry
            }
        }

        val fallback = byId["fallback"] ?: entries.last()
        return if (bestEntry != null && bestScore >= 4) {
            KbMatch(bestEntry, bestScore)
        } else {
            KbMatch(fallback, bestScore)
        }
    }

    fun extractAudioFile(entry: KbEntry): File {
        // Use external files dir first (readable by voiceservice), falling back to internal filesDir.
        val baseDir = context.getExternalFilesDir("kb_audio") ?: File(context.filesDir, "kb_audio")
        if (!baseDir.exists()) baseDir.mkdirs()
        val outFile = File(baseDir, entry.audioFile)
        context.assets.open("kb/audio/${entry.audioFile}").use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        outFile.setReadable(true, false)
        return outFile
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
