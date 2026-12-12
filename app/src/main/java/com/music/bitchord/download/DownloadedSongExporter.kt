package com.music.bitchord.download

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

object DownloadedSongExporter {

    data class Progress(val completed: Int, val total: Int)

    data class Failure(val track: String, val reason: String)

    data class Summary(
        val exported: Int,
        val playlists: Int,
        val failures: List<Failure>,
    )

    suspend fun export(
        context: Context,
        treeUri: Uri,
        onProgress: suspend (Progress) -> Unit,
    ): Summary = withContext(Dispatchers.IO) {
        val songs = Downloads.getDownloadedSongs(context)
        if (songs.isEmpty()) return@withContext Summary(0, 0, emptyList())

        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val destination = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val names = childNames(context, treeUri, rootId)
        val failures = mutableListOf<Failure>()
        var exported = 0
        var playlists = 0

        onProgress(Progress(0, songs.size))
        songs.forEachIndexed { index, song ->
            val created = mutableListOf<Uri>()
            try {
                val source = song.localUri?.let(Uri::parse) ?: error("No saved audio file")
                val displayName = sourceName(context, source)
                if (isOfflinePackage(source, displayName)) {
                    exportOfflinePackage(context, source, song, destination, names, created)
                    playlists++
                } else {
                    val extension = extensionOf(context, source, displayName)
                        ?: error("Could not determine the audio file type")
                    val name = DownloadStore.fileNameFor(song, extension)
                    val output = createDocument(
                        context,
                        destination,
                        names,
                        created,
                        mimeType(extension),
                        name,
                    )
                    copyUri(context, source, output)
                    copyArtworkSidecar(context, song, name.substringBeforeLast('.'), destination, names, created)
                }
                exported++
            } catch (cancelled: CancellationException) {
                deleteCreated(context, created)
                throw cancelled
            } catch (failure: Exception) {
                deleteCreated(context, created)
                failures += Failure(song.title, failure.message ?: "Could not export this track")
            }
            onProgress(Progress(index + 1, songs.size))
        }
        Summary(exported, playlists, failures)
    }

    private fun childNames(context: Context, treeUri: Uri, rootId: String): MutableSet<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        val names = mutableSetOf<String>()
        val cursor = context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        ) ?: error("Could not list the selected folder")
        cursor.use {
            val nameColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (it.moveToNext()) names += it.getString(nameColumn)
        }
        return names
    }

    private fun sourceName(context: Context, uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path ?: error("Invalid saved file URI")).name
        val queried = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        }
        return queried ?: uri.lastPathSegment?.substringAfterLast('/') ?: error("Could not read the audio file name")
    }

    private fun extensionOf(context: Context, uri: Uri, name: String): String? {
        val fromName = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (fromName.matches(EXTENSION)) return fromName
        val mime = context.contentResolver.getType(uri)
        return MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase(Locale.ROOT)
            ?.takeIf { it.matches(EXTENSION) }
    }

    private fun isOfflinePackage(uri: Uri, name: String): Boolean =
        uri.scheme == "file" && name.equals("playlist.m3u8", ignoreCase = true)

    private suspend fun exportOfflinePackage(
        context: Context,
        playlistUri: Uri,
        song: Song,
        destination: Uri,
        names: MutableSet<String>,
        created: MutableList<Uri>,
    ) {
        val playlistFile = File(playlistUri.path ?: error("Invalid offline playlist URI"))
        val packageDir = playlistFile.parentFile ?: error("Offline playlist has no package folder")
        val canonicalDir = packageDir.canonicalFile
        val playlist = playlistFile.readText()
        val references = linkedSetOf<String>()
        playlist.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#")) {
                URI_ATTRIBUTE.findAll(trimmed).forEach { references += it.groupValues[1] }
            } else if (trimmed.isNotEmpty()) {
                references += trimmed
            }
        }
        if (references.isEmpty()) error("Offline playlist contains no audio segments")

        val playlistName = DownloadStore.fileNameFor(song, "m3u8")
        val stem = playlistName.substringBeforeLast('.')
        val rewrittenReferences = linkedMapOf<String, String>()
        references.forEachIndexed { index, reference ->
            require(reference.isNotBlank() && !reference.contains('/') && !reference.contains('\\')) {
                "Offline playlist contains an invalid segment path"
            }
            val source = File(canonicalDir, reference).canonicalFile
            require(source.parentFile == canonicalDir && source.isFile) {
                "Offline audio segment is missing"
            }
            val segmentName = uniqueName(names, "$stem.segment-${index.toString().padStart(5, '0')}.m4s")
            val output = createDocument(context, destination, names, created, OCTET_STREAM, segmentName)
            copyFile(context, source, output)
            rewrittenReferences[reference] = segmentName
        }

        listOf("cover.jpg", "cover.png", "lyrics.lrc").forEach { sidecarName ->
            val sidecar = File(canonicalDir, sidecarName)
            if (!sidecar.isFile) return@forEach
            val outputName = uniqueName(names, "$stem.$sidecarName")
            val output = createDocument(
                context,
                destination,
                names,
                created,
                mimeType(sidecar.extension),
                outputName,
            )
            copyFile(context, sidecar, output)
        }

        val rewrittenPlaylist = playlist.lineSequence().joinToString("\n") { line ->
            val rewrittenAttributes = URI_ATTRIBUTE.replace(line) { match ->
                val replacement = rewrittenReferences[match.groupValues[1]]
                    ?: error("Offline playlist references an unknown segment")
                "URI=\"$replacement\""
            }
            if (line.trim().startsWith("#")) rewrittenAttributes
            else rewrittenReferences[line.trim()] ?: line
        } + "\n"
        val outputPlaylist = createDocument(
            context,
            destination,
            names,
            created,
            HLS_MIME_TYPE,
            uniqueName(names, playlistName),
        )
        context.contentResolver.openOutputStream(outputPlaylist, "w")?.bufferedWriter()?.use {
            it.write(rewrittenPlaylist)
        } ?: error("Could not write the exported playlist")
    }

    private suspend fun copyUri(context: Context, source: Uri, destination: Uri) {
        val input = context.contentResolver.openInputStream(source)
            ?: error("Could not open the saved audio file")
        input.use { from ->
            val output = context.contentResolver.openOutputStream(destination, "w")
                ?: error("Could not create the exported audio file")
            output.use { to -> copyCancellable(from, to) }
        }
    }

    private suspend fun copyFile(context: Context, source: File, destination: Uri) {
        source.inputStream().use { from ->
            val output = context.contentResolver.openOutputStream(destination, "w")
                ?: error("Could not create ${source.name}")
            output.use { to -> copyCancellable(from, to) }
        }
    }

    private suspend fun copyArtworkSidecar(
        context: Context,
        song: Song,
        stem: String,
        destination: Uri,
        names: MutableSet<String>,
        created: MutableList<Uri>,
    ) {
        val firstCreated = created.size
        try {
            val artworkUri = song.thumbnailUrl?.let(Uri::parse) ?: return
            if (artworkUri.scheme != "file" && artworkUri.scheme != "content") return
            val mime = context.contentResolver.getType(artworkUri)
            val extension = extensionOf(context, artworkUri, sourceName(context, artworkUri))
                ?: mime?.substringAfter('/')?.takeIf { it.matches(EXTENSION) }
                ?: return
            if (mime != null && !mime.startsWith("image/")) return
            val output = createDocument(
                context,
                destination,
                names,
                created,
                mime ?: mimeType(extension),
                uniqueName(names, "$stem.cover.$extension"),
            )
            copyUri(context, artworkUri, output)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            deleteCreated(context, created.drop(firstCreated))
            repeat(created.size - firstCreated) { created.removeAt(created.lastIndex) }
            android.util.Log.w(TAG, "could not export artwork for ${song.title}: ${failure.message}")
        }
    }

    private fun createDocument(
        context: Context,
        parent: Uri,
        names: MutableSet<String>,
        created: MutableList<Uri>,
        mimeType: String,
        requestedName: String,
    ): Uri {
        val name = if (requestedName in names) uniqueName(names, requestedName) else requestedName
        val uri = DocumentsContract.createDocument(context.contentResolver, parent, mimeType, name)
            ?: error("Could not create $name in the selected folder")
        names += name
        created += uri
        return uri
    }

    private fun uniqueName(names: Set<String>, requested: String): String {
        if (requested !in names) return requested
        val extension = requested.substringAfterLast('.', "").takeIf { it.isNotEmpty() }
        val stem = if (extension == null) requested else requested.removeSuffix(".$extension")
        var index = 2
        while (true) {
            val candidate = if (extension == null) "$stem ($index)" else "$stem ($index).$extension"
            if (candidate !in names) return candidate
            index++
        }
    }

    private suspend fun copyCancellable(input: InputStream, output: OutputStream) {
        val coroutineContext = currentCoroutineContext()
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        output.flush()
    }

    private fun deleteCreated(context: Context, created: List<Uri>) {
        created.asReversed().forEach { uri ->
            val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                .getOrDefault(false)
            if (!deleted) android.util.Log.w(TAG, "could not remove incomplete export $uri")
        }
    }

    private fun mimeType(extension: String): String = when (extension.lowercase(Locale.ROOT)) {
        "m3u8" -> HLS_MIME_TYPE
        "m4a", "mp4" -> "audio/mp4"
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg", "opus" -> "audio/ogg"
        "webm" -> "audio/webm"
        "aac" -> "audio/aac"
        "lrc" -> "text/plain"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: OCTET_STREAM
    }

    private val EXTENSION = Regex("""[a-z0-9]{1,8}""")
    private val URI_ATTRIBUTE = Regex("""URI="([^"]+)"""")
    private const val HLS_MIME_TYPE = "application/vnd.apple.mpegurl"
    private const val OCTET_STREAM = "application/octet-stream"
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val TAG = "DownloadedSongExporter"
}
