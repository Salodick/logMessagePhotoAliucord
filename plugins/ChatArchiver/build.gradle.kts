version = "1.0.0" // Plugin version. Increment this to trigger an update
description = "Logs messages and saves attachments (photos/files) locally before they can be deleted."aliucord {
    // Changelog of your plugin
    changelog.set(
        """
        # 1.0.0
        * Initial plugin release!
        """.trimIndent(),
    )
    // Image or Gif that will be shown at the top of your changelog page
    // changelogMedia.set("https://cool.png")

    // Add additional authors to this plugin
    // author("Name", 0L, hyperlink = true)
    // author("Name", 0L, hyperlink = true)

    // Excludes this plugin from publishing and global plugin repositories.
    // Set this to false if the plugin is unfinished
    deploy.set(true)

    // Builds and deploys this plugin but excludes it from global plugin repositories.
    // Set this if the plugin has reached EOL but a last update should still occur.
    // deployHidden.set(true)
}

package com.github.yournamehere

/**
 * ChatArchiver
 * ------------
 * Logs message text (including edits and deletions) AND downloads/saves
 * attachments (images, videos, files) to local storage as soon as a message
 * is seen — so the files survive even after the original message or its
 * Discord CDN link is deleted.
 *
 * Architecturally inspired by Juby210's "MessageLogger" plugin for Aliucord,
 * which this does not modify or redistribute.
 */

import android.content.Context
import android.os.Environment
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.aliucord.Utils
import com.aliucord.annotations.AliucordPlugin
import com.aliucord.entities.Plugin
import com.discord.stores.StoreStream
import com.lytefast.flexinput.model.Attachment
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.concurrent.Executors

@AliucordPlugin
class ChatArchiver : Plugin() {

    private val executor = Executors.newFixedThreadPool(2)
    private var db: ArchiveDb? = null

    private val rootDir: File
        get() = File(Environment.getExternalStorageDirectory(), "Aliucord/ChatArchiver")

    private val mediaDir: File
        get() = File(rootDir, "media").apply { mkdirs() }

    override fun start(context: Context) {
        rootDir.mkdirs()
        db = ArchiveDb(context, File(rootDir, "archive.db").absolutePath)
        subscribeToMessageEvents()
    }

    override fun stop(context: Context) {
        unsubscribeFromMessageEvents()
        executor.shutdownNow()
        db?.close()
    }

    private val onMessageCreate: (Any) -> Unit = { event ->
        try {
            val message = extractMessage(event)
            if (message != null) {
                db?.upsertMessage(message)
                archiveAttachments(message)
            }
        } catch (e: Throwable) {
            logError("onMessageCreate failed", e)
        }
    }

    private val onMessageUpdate: (Any) -> Unit = { event ->
        try {
            val message = extractMessage(event)
            if (message != null) {
                db?.getMessage(message.id)?.let { old ->
                    db?.insertEditHistory(message.id, old.content, old.timestamp)
                }
                db?.upsertMessage(message)
                archiveAttachments(message)
            }
        } catch (e: Throwable) {
            logError("onMessageUpdate failed", e)
        }
    }

    private val onMessageDelete: (Any) -> Unit = { event ->
        try {
            val messageId = extractMessageId(event)
            if (messageId != null) {
                db?.markDeleted(messageId)
            }
        } catch (e: Throwable) {
            logError("onMessageDelete failed", e)
        }
    }

    private fun subscribeToMessageEvents() {
        StoreStream.getDispatcher().let { dispatcher ->
            dispatcher.subscribe("MESSAGE_CREATE", onMessageCreate)
            dispatcher.subscribe("MESSAGE_UPDATE", onMessageUpdate)
            dispatcher.subscribe("MESSAGE_DELETE", onMessageDelete)
            dispatcher.subscribe("MESSAGE_DELETE_BULK", onMessageDelete)
        }
    }

    private fun unsubscribeFromMessageEvents() {
        StoreStream.getDispatcher().let { dispatcher ->
            dispatcher.unsubscribe("MESSAGE_CREATE", onMessageCreate)
            dispatcher.unsubscribe("MESSAGE_UPDATE", onMessageUpdate)
            dispatcher.unsubscribe("MESSAGE_DELETE", onMessageDelete)
            dispatcher.unsubscribe("MESSAGE_DELETE_BULK", onMessageDelete)
        }
    }

    private fun archiveAttachments(message: ArchivedMessage) {
        if (message.attachmentUrls.isEmpty()) return

        executor.submit {
            for ((index, url) in message.attachmentUrls.withIndex()) {
                try {
                    val fileName = sanitizeFileName(
                        "${message.channelId}_${message.id}_${index}_${url.substringAfterLast('/').substringBefore('?')}"
                    )
                    val outFile = File(mediaDir, fileName)
                    if (outFile.exists()) continue

                    URL(url).openStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                } catch (e: Throwable) {
                    logError("Failed to download attachment: $url", e)
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(180)

    private fun extractMessage(event: Any): ArchivedMessage? {
        val raw = Utils.reflect(event, "message") ?: Utils.reflect(event, "model") ?: return null
        val id = Utils.reflect(raw, "id") as? Long ?: return null
        val channelId = Utils.reflect(raw, "channelId") as? Long ?: 0L
        val content = Utils.reflect(raw, "content") as? String ?: ""
        val author = Utils.reflect(raw, "author")
        val authorName = Utils.reflect(author ?: Any(), "username") as? String ?: "unknown"
        val timestamp = System.currentTimeMillis()

        @Suppress("UNCHECKED_CAST")
        val attachments = (Utils.reflect(raw, "attachments") as? List<Attachment>) ?: emptyList()
        val urls = attachments.mapNotNull { it.url }

        return ArchivedMessage(
            id = id,
            channelId = channelId,
            authorName = authorName,
            content = content,
            timestamp = timestamp,
            attachmentUrls = urls
        )
    }

    private fun extractMessageId(event: Any): Long? =
        Utils.reflect(event, "id") as? Long
            ?: (Utils.reflect(event, "message") as? Any)?.let { Utils.reflect(it, "id") as? Long }

    private fun logError(msg: String, e: Throwable) {
        com.aliucord.Logger("ChatArchiver").error(msg, e)
    }
}

data class ArchivedMessage(
    val id: Long,
    val channelId: Long,
    val authorName: String,
    val content: String,
    val timestamp: Long,
    val attachmentUrls: List<String>
)

private class ArchiveDb(context: Context, dbPath: String) :
    SQLiteOpenHelper(context, dbPath, null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id INTEGER PRIMARY KEY,
                channel_id INTEGER,
                author TEXT,
                content TEXT,
                timestamp INTEGER,
                deleted INTEGER DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS edit_history (
                message_id INTEGER,
                old_content TEXT,
                edited_at INTEGER
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun upsertMessage(m: ArchivedMessage) {
        writableDatabase.execSQL(
            """
            INSERT INTO messages (id, channel_id, author, content, timestamp, deleted)
            VALUES (?, ?, ?, ?, ?, 0)
            ON CONFLICT(id) DO UPDATE SET content = excluded.content, timestamp = excluded.timestamp
            """.trimIndent(),
            arrayOf(m.id, m.channelId, m.authorName, m.content, m.timestamp)
        )
    }

    fun getMessage(id: Long): ArchivedMessage? {
        readableDatabase.rawQuery(
            "SELECT id, channel_id, author, content, timestamp FROM messages WHERE id = ?",
            arrayOf(id.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return ArchivedMessage(
                    id = cursor.getLong(0),
                    channelId = cursor.getLong(1),
                    authorName = cursor.getString(2),
                    content = cursor.getString(3),
                    timestamp = cursor.getLong(4),
                    attachmentUrls = emptyList()
                )
            }
        }
        return null
    }

    fun insertEditHistory(messageId: Long, oldContent: String, editedAt: Long) {
        writableDatabase.execSQL(
            "INSERT INTO edit_history (message_id, old_content, edited_at) VALUES (?, ?, ?)",
            arrayOf(messageId, oldContent, editedAt)
        )
    }

    fun markDeleted(messageId: Long) {
        writableDatabase.execSQL(
            "UPDATE messages SET deleted = 1 WHERE id = ?",
            arrayOf(messageId)
        )
    }
}
