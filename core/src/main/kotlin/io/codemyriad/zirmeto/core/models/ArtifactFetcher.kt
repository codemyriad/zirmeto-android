package io.codemyriad.zirmeto.core.models

import com.github.luben.zstd.ZstdIOException
import com.github.luben.zstd.ZstdInputStream
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.requireUser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Downloads pinned artifacts. A file is installed only after its size and SHA-256 match, and a verified file is never
 * replaced. An interrupted download keeps its `.part` file (through failures and process death) and resumes it with
 * an HTTP Range request; a `.part` that cannot be the artifact is deleted. A transfer that ends early keeps its
 * prefix and fails with [Failure.DOWNLOAD]. Free-space checks count only the bytes still to fetch ([bytesToFetch]),
 * because a kept `.part` already holds the rest.
 *
 * Redirects are followed by hand, only as [RedirectPolicy] allows: HTTPS to [ModelCatalog.DOWNLOAD_HOSTS], at
 * most five hops. Any other redirect fails the file with [Failure.DOWNLOAD] and keeps its `.part`.
 *
 * Every request asks for `Accept-Encoding: identity`: the bytes counted, resumed and hashed are the file's own, never
 * a transfer encoding of them. A resumed request also sends `If-Range` with the entity tag of the pinned file, which
 * the model host gives as its quoted SHA-256: a server holding other bytes answers the whole file (`200`), and the
 * download restarts from zero.
 *
 * Every request, and each redirect hop, names the app in `User-Agent` (coordination D54): the caller's `userAgent`,
 * which the app builds once from its version. The HTTP stack's own default (Dalvik's or Java's) never reaches the
 * host.
 */
@Suppress("TooManyFunctions") // one HTTP client for the model host: fetch, resume, decompress and read, and helpers
object ArtifactFetcher {
    private const val TIMEOUT_MS = 30_000

    /** Space left free on top of what a download writes (32 MiB). */
    const val SLACK_BYTES = 32 * 1024 * 1024L
    private const val BUFFER_BYTES = 128 * 1024
    private const val PROGRESS_INTERVAL_MS = 500L
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    private const val HTTP_TEMPORARY_REDIRECT = 307
    private const val HTTP_PERMANENT_REDIRECT = 308
    private val redirectCodes = setOf(
        HttpURLConnection.HTTP_MOVED_PERM,
        HttpURLConnection.HTTP_MOVED_TEMP,
        HttpURLConnection.HTTP_SEE_OTHER,
        HTTP_TEMPORARY_REDIRECT,
        HTTP_PERMANENT_REDIRECT,
    )

    /**
     * Hex SHA-256 of [file], checking for interruption between blocks. [onBytes] receives the bytes hashed so far:
     * after the first block, then at most every half second, and always once at the end with the file's length (a
     * block that reaches the end is reported only there, after the last interruption check).
     */
    fun digest(file: File, onBytes: (Long) -> Unit = {}): String {
        val hash = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var lastUpdate = 0L
        val length = file.length()
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(BUFFER_BYTES)
            while (true) {
                requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                val count = input.read(bytes)
                if (count < 0) break
                hash.update(bytes, 0, count)
                done += count
                if (done < length && System.currentTimeMillis() - lastUpdate > PROGRESS_INTERVAL_MS) {
                    onBytes(done)
                    lastUpdate = System.currentTimeMillis()
                }
            }
        }
        onBytes(done)
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The bytes of [artifact] still to download into [directory]: none when the file is already there at its size
     * (a kept compressed download, which [fetch] hashes and keeps), else its size less a `.part` that can still be
     * its prefix. A longer `.part` is deleted by [fetch], so it saves nothing.
     */
    fun bytesToFetch(artifact: Artifact, directory: File): Long {
        if (File(directory, artifact.name).length() == artifact.size) return 0
        val kept = File(directory, "${artifact.name}.part").length()
        return if (kept > artifact.size) artifact.size else artifact.size - kept
    }

    /**
     * Places [artifact] in [directory] unless a verified copy is already there. The download goes to a
     * `.part` file that replaces nothing until its size and SHA-256 match. [progress] receives the bytes
     * done so far and whether they are being verified rather than downloaded: while downloading, the bytes in the
     * `.part`; while verifying, the bytes hashed so far (from 0 up to the artifact's size, which always comes last).
     * [userAgent] goes with every request; [redirects] decides which redirects are followed.
     *
     * A `.part` left by an earlier attempt is resumed with `Range: bytes=<length>-` and `If-Range: "<sha256>"`. A
     * `206` answer is accepted
     * only when its `Content-Range` starts at that length and its total is the pinned size; a `200` answer restarts
     * from zero. A known Content-Length must match the pinned whole file or the declared range, and a range cannot
     * deliver bytes past its declared end. A `206` that ends before the artifact's last byte keeps what it
     * brought and fails with [Failure.DOWNLOAD], so the next attempt resumes further on. On a size or SHA-256
     * mismatch the `.part` is deleted. A shorter lengthless transfer keeps its prefix too. The 30 s read timeout stays:
     * interrupting the thread does not unblock
     * `HttpURLConnection`.
     */
    @Suppress("LongParameterList") // where from, what, where to, how to ask, and the progress
    fun fetch(
        url: String,
        artifact: Artifact,
        directory: File,
        userAgent: String,
        redirects: RedirectPolicy = RedirectPolicy.DOWNLOADS,
        progress: (Long, Boolean) -> Unit,
    ) {
        localIo { Files.createDirectories(directory.toPath()) }
        val destination = File(directory, artifact.name)
        val checking: (Long) -> Unit = { progress(it, true) }
        if (destination.length() == artifact.size && installDigest(destination, checking) == artifact.sha256) {
            progress(artifact.size, true)
            return
        }
        val partial = File(directory, "${artifact.name}.part")
        // A longer file cannot be a prefix of the artifact.
        if (partial.length() > artifact.size) partial.delete()
        val offset = partial.length()
        requireUser(directory.usableSpace > artifact.size - offset + SLACK_BYTES, Failure.SPACE)
        if (offset < artifact.size) download(url, artifact, partial, Ask(userAgent, redirects), progress)
        progress(0, true)
        if (partial.length() != artifact.size || installDigest(partial, checking) != artifact.sha256) {
            partial.delete()
            throw UserFacingException(Failure.VERIFY)
        }
        // On the storage device before the rename makes it the verified file.
        sync(partial)
        install(partial, destination)
        progress(artifact.size, true)
    }

    /** How every request is made: the app's User-Agent and the redirects it may follow. */
    private data class Ask(val userAgent: String, val redirects: RedirectPolicy)

    /** Downloads the rest of [artifact] into [partial], from its current length on. */
    private fun download(url: String, artifact: Artifact, partial: File, ask: Ask, progress: (Long, Boolean) -> Unit) {
        val offset = partial.length()
        val connection = open(url, offset, "\"${artifact.sha256}\"", ask)
        try {
            // Where a 206 answer's range ends (exclusive); null for a whole 200 answer.
            val rangeEnd = resumes(connection, artifact, partial, offset)
            val first = if (rangeEnd != null) offset else 0L
            val end = rangeEnd ?: artifact.size
            // Refuse inconsistent framing before waiting for a body that cannot be this pinned response.
            val length = connection.contentLengthLong
            requireUser(length < 0 || length == end - first, Failure.VERIFY)
            val received = connection.inputStream.buffered().use { input ->
                val file = localIo { FileOutputStream(partial, first > 0).buffered() }
                LocalWrites(file).use { output ->
                    copy(input, output, first, end) { progress(it, false) }
                }
            }
            // A connection that closed before the announced end leaves a prefix, and so does a range that stops
            // short of the artifact's end: keep it for the next attempt.
            val expected = artifact.size
            if (received < expected) {
                throw UserFacingException(Failure.DOWNLOAD, "Transfer ended at $received of $expected bytes")
            }
        } catch (error: UserFacingException) {
            // More bytes than the artifact has, or another file: the partial download cannot be finished.
            if (error.failure == Failure.VERIFY) partial.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    /** Keep local write/flush/close errors distinct from socket read errors in the same copy loop. */
    private class LocalWrites(private val output: OutputStream) : OutputStream() {
        override fun write(value: Int) = localIo { output.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) = localIo { output.write(bytes, offset, length) }
        override fun flush() = localIo { output.flush() }
        override fun close() = localIo { output.close() }
    }

    private inline fun <T> localIo(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        throw UserFacingException(localFailure(error), error.message ?: "I/O").apply { initCause(error) }
    }

    /** Classify install I/O without changing digest's IOException contract for installed-model validation. */
    private fun installDigest(file: File, onBytes: (Long) -> Unit): String = localIo { digest(file, onBytes) }

    /** Same-directory atomic rename, retaining the I/O cause (including ENOSPC) if it fails. */
    private fun install(source: File, destination: File) = localIo {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Reads the whole answer to a GET of [url], at most [limit] bytes, following the redirects [redirects] allows
     * (the model host's manifest), with [userAgent] on every request. An answer other than `200` or shorter than it
     * announced fails with [Failure.DOWNLOAD]; a longer one with [Failure.VERIFY].
     */
    fun read(
        url: String,
        limit: Long,
        userAgent: String,
        redirects: RedirectPolicy = RedirectPolicy.DOWNLOADS,
    ): ByteArray {
        val connection = open(url, 0, null, Ask(userAgent, redirects))
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw UserFacingException(Failure.DOWNLOAD, "HTTP $status")
            val announced = connection.contentLengthLong
            requireUser(announced <= limit, Failure.VERIFY)
            val body = ByteArrayOutputStream()
            val received = connection.inputStream.buffered().use { copy(it, body, 0, limit) {} }
            if (received < announced) {
                throw UserFacingException(Failure.DOWNLOAD, "Transfer ended at $received of $announced bytes")
            }
            return body.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Connects to [url] (asking for the bytes from [offset] on, when it is not 0, if the entity tag is still
     * [ifRange]) and follows the redirects [ask] allows, sending the same request, User-Agent included, each time.
     * Returns the connection of the first answer that is not a redirect, with its status read.
     */
    private fun open(url: String, offset: Long, ifRange: String?, ask: Ask): HttpURLConnection {
        var target = URL(url)
        var hop = 0
        while (true) {
            val connection = target.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", ask.userAgent)
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) {
                connection.setRequestProperty("Range", "bytes=$offset-")
                ifRange?.let { connection.setRequestProperty("If-Range", it) }
            }
            val status = try {
                connection.responseCode
            } catch (error: IOException) {
                connection.disconnect()
                throw error
            }
            if (status !in redirectCodes) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            hop += 1
            target = ask.redirects.next(target, location, hop)
        }
    }

    /**
     * Whether [connection]'s answer continues the [offset] bytes of [partial]: for a `206` whose range starts there,
     * ends inside the artifact and has the pinned size as its total, the offset just past the range's last byte;
     * null for a whole `200` answer. Any other answer fails; an unsatisfiable range also deletes [partial], because
     * the server's file is shorter than it.
     */
    private fun resumes(connection: HttpURLConnection, artifact: Artifact, partial: File, offset: Long): Long? {
        val status = connection.responseCode
        if (status == HttpURLConnection.HTTP_OK) return null
        if (status != HttpURLConnection.HTTP_PARTIAL || offset == 0L) {
            if (status == HTTP_RANGE_NOT_SATISFIABLE) partial.delete()
            throw UserFacingException(Failure.DOWNLOAD, "HTTP $status")
        }
        val header = connection.getHeaderField("Content-Range").orEmpty().trim()
        val range = contentRange.matchEntire(header)?.destructured?.toList()?.map { it.toLongOrNull() }
        val (start, end, total) = range ?: throw UserFacingException(Failure.VERIFY, "Content-Range $header")
        val ends = end != null && end >= offset && end < artifact.size
        requireUser(start == offset && total == artifact.size && ends, Failure.VERIFY)
        return requireNotNull(end) + 1
    }

    /**
     * Copies [input] to [output] and returns the byte count, starting from [start]. A count above [limit] fails
     * with [Failure.VERIFY]. [progress] receives the count at most every half second.
     */
    private fun copy(
        input: InputStream,
        output: OutputStream,
        start: Long,
        limit: Long,
        progress: (Long) -> Unit,
    ): Long {
        val bytes = ByteArray(BUFFER_BYTES)
        var count = start
        var lastUpdate = 0L
        while (true) {
            requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
            val read = input.read(bytes)
            if (read < 0) return count
            count += read
            requireUser(count <= limit, Failure.VERIFY)
            output.write(bytes, 0, read)
            if (System.currentTimeMillis() - lastUpdate > PROGRESS_INTERVAL_MS) {
                progress(count)
                lastUpdate = System.currentTimeMillis()
            }
        }
    }

    /**
     * Like [fetch] for a Zstandard-compressed [download] of [artifact] (each model file on the model host is its own
     * seekable Zstandard object). The compressed file is fetched and verified (size and SHA-256), then decompressed
     * to a `.part` file that replaces nothing until the decompressed size and SHA-256 match. The verified compressed
     * file is not kept; its own `.part` is resumed like any other.
     *
     * [progress] counts in bytes of [download], as for [fetch]. While verifying, the count covers the whole check:
     * hashing the compressed file, decompressing it and hashing the result, each share in proportion to the bytes
     * it reads or writes, so "Checking files" rises once from 0 to the download's size.
     */
    @Suppress("LongParameterList") // the two pins, where they go and how: no smaller shape reads better
    fun fetchZstd(
        url: String,
        download: Artifact,
        artifact: Artifact,
        directory: File,
        userAgent: String,
        redirects: RedirectPolicy = RedirectPolicy.DOWNLOADS,
        progress: (Long, Boolean) -> Unit,
    ) {
        localIo { Files.createDirectories(directory.toPath()) }
        val destination = File(directory, artifact.name)
        val existing = scaled(download.size, artifact.size)
        val installed = artifact.installedIn(directory) &&
            installDigest(destination) { progress(existing(it), true) } == artifact.sha256
        if (installed) {
            progress(download.size, true)
            return
        }
        // A kept `.part` of the compressed file already holds its share; the decompressed copy needs all of its own.
        val needed = bytesToFetch(download, directory) + artifact.size + SLACK_BYTES
        requireUser(directory.usableSpace > needed, Failure.SPACE)
        val compressed = File(directory, download.name)
        // The check reads the download once and writes and reads the decompressed file once each.
        val check = scaled(download.size, download.size + 2 * artifact.size)
        fetch(url, download, directory, userAgent, redirects) { bytes, verifying ->
            // fetch ends with the download's size once it is installed; the check is not over yet.
            if (verifying) progress(check(minOf(bytes, download.size)), true) else progress(bytes, false)
        }
        try {
            decompress(compressed, artifact, directory) { progress(check(download.size + it), true) }
        } catch (error: UserFacingException) {
            // A cancel, a full disk or a local write error leaves the verified download for the next attempt; only
            // bytes that do not decode to the pinned file make it useless.
            if (error.failure == Failure.VERIFY) compressed.delete()
            throw error
        }
        compressed.delete()
        progress(download.size, true)
    }

    /** Maps a count out of [of] to the same share of [to]. */
    private fun scaled(to: Long, of: Long): (Long) -> Long =
        { done -> if (of <= 0) to else (to.toDouble() * done.coerceIn(0, of) / of).toLong() }

    /**
     * Decompresses a verified Zstandard [source] into [directory] as [artifact], or fails without a file. A stream
     * that does not decode, or decodes to other bytes, fails with [Failure.VERIFY]; a full disk with [Failure.SPACE];
     * any other local I/O error with [Failure.INSTALL]. The file is on the storage device before its rename.
     * [progress] receives the bytes written, then the artifact's size plus the bytes hashed (up to twice its size).
     */
    fun decompress(source: File, artifact: Artifact, directory: File, progress: (Long) -> Unit = {}) =
        decompressStream({ source.inputStream() }, artifact, directory, progress)

    /** Stream a packaged object straight to the verified install, without staging another compressed copy. */
    fun decompressStream(
        source: () -> InputStream,
        artifact: Artifact,
        directory: File,
        progress: (Long) -> Unit = {},
    ) {
        val destination = File(directory, artifact.name)
        val partial = File(directory, "${artifact.name}.part")
        try {
            // Seekable Zstandard ends with a skippable seek-table frame, which the decoder skips.
            ZstdInputStream(source().buffered()).use { input ->
                FileOutputStream(partial).use { file ->
                    val output = file.buffered()
                    copy(input, output, 0, artifact.size, progress)
                    output.flush()
                    file.fd.sync()
                }
            }
            val matches = partial.length() == artifact.size &&
                digest(partial) { progress(artifact.size + it) } == artifact.sha256
            requireUser(matches, Failure.VERIFY)
            install(partial, destination)
        } catch (error: ZstdIOException) {
            throw UserFacingException(Failure.VERIFY, error.message ?: "Zstandard").apply { initCause(error) }
        } catch (error: IOException) {
            throw UserFacingException(localFailure(error), error.message ?: "I/O").apply { initCause(error) }
        } finally {
            partial.delete()
        }
    }

    /** Flushes [file] to the storage device; a failure is a local install error. */
    private fun sync(file: File) {
        try {
            RandomAccessFile(file, "rw").use { it.fd.sync() }
        } catch (error: IOException) {
            throw UserFacingException(localFailure(error), error.message ?: "fsync").apply { initCause(error) }
        }
    }

    /** [Failure.SPACE] for a full disk (ENOSPC), else [Failure.INSTALL]. */
    fun localFailure(error: IOException): Failure {
        val message = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        val full = "ENOSPC" in message || message.contains("No space left", ignoreCase = true)
        return if (full) Failure.SPACE else Failure.INSTALL
    }
}
