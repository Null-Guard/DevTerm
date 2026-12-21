package com.example.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight built-in HTTP client implementing common `curl` flags via OkHttp
 * so `curl` works natively inside DebTerm without needing root/PRoot to run
 * Debian glibc ELF binaries. Supports live HTTP/HTTPS requests, headers,
 * redirects, output files, and coroutine cancellation (Ctrl+C).
 */
class CurlClient(
    private val homeDir: File
) {
    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun execute(
        args: List<String>,
        currentDir: File,
        onText: suspend (String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        if (args.isEmpty()) {
            onText("curl: try 'curl --help' for usage\n")
            return@withContext 2
        }

        var headOnly = false
        var includeHeaders = false
        var followRedirects = false
        var silent = false
        var showError = false
        var failOnHttpError = false
        var verbose = false
        var remoteName = false
        var outputPath: String? = null
        var method: String? = null
        var userAgent = "DebTerm-curl/1.0"
        var bodyData: String? = null
        val headers = mutableListOf<Pair<String, String>>()
        val urls = mutableListOf<String>()

        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "--help" || arg == "-h" -> {
                    onText(helpText())
                    return@withContext 0
                }
                arg == "--version" || arg == "-V" -> {
                    onText("DebTerm built-in curl 1.0 (OkHttp, TLS/HTTPS enabled)\n")
                    return@withContext 0
                }
                arg == "--head" -> headOnly = true
                arg == "--include" -> includeHeaders = true
                arg == "--location" -> followRedirects = true
                arg == "--silent" -> silent = true
                arg == "--show-error" -> showError = true
                arg == "--fail" -> failOnHttpError = true
                arg == "--verbose" -> verbose = true
                arg == "--remote-name" -> remoteName = true
                arg == "--output" || arg == "-o" -> {
                    outputPath = args.getOrNull(++i) ?: run {
                        onText("curl: option $arg requires an argument\n")
                        return@withContext 2
                    }
                }
                arg == "--request" || arg == "-X" -> {
                    method = args.getOrNull(++i)?.uppercase() ?: run {
                        onText("curl: option $arg requires an argument\n")
                        return@withContext 2
                    }
                }
                arg == "--header" || arg == "-H" -> {
                    val h = args.getOrNull(++i) ?: run {
                        onText("curl: option $arg requires an argument\n")
                        return@withContext 2
                    }
                    val colon = h.indexOf(':')
                    if (colon > 0) {
                        headers.add(h.substring(0, colon).trim() to h.substring(colon + 1).trim())
                    }
                }
                arg == "--data" || arg == "-d" || arg == "--data-raw" -> {
                    bodyData = args.getOrNull(++i) ?: run {
                        onText("curl: option $arg requires an argument\n")
                        return@withContext 2
                    }
                }
                arg == "--user-agent" || arg == "-A" -> {
                    userAgent = args.getOrNull(++i) ?: run {
                        onText("curl: option $arg requires an argument\n")
                        return@withContext 2
                    }
                }
                arg.startsWith("-") && !arg.startsWith("--") && arg.length > 1 -> {
                    // Handle combined short flags like -sL, -IL, -fsSL, -sLo
                    val flags = arg.drop(1)
                    var fi = 0
                    while (fi < flags.length) {
                        when (val f = flags[fi]) {
                            'I' -> headOnly = true
                            'i' -> includeHeaders = true
                            'L' -> followRedirects = true
                            's' -> silent = true
                            'S' -> showError = true
                            'f' -> failOnHttpError = true
                            'v' -> verbose = true
                            'O' -> remoteName = true
                            'o' -> {
                                val rest = flags.substring(fi + 1)
                                outputPath = if (rest.isNotEmpty()) {
                                    fi = flags.length
                                    rest
                                } else {
                                    args.getOrNull(++i) ?: run {
                                        onText("curl: option -o requires a filename\n")
                                        return@withContext 2
                                    }
                                }
                            }
                            else -> onText("curl: ignoring unsupported flag '-$f'\n")
                        }
                        fi++
                    }
                }
                arg.startsWith("--") -> {
                    onText("curl: ignoring unsupported option '$arg'\n")
                }
                else -> urls.add(arg)
            }
            i++
        }

        val rawUrl = urls.firstOrNull()
        if (rawUrl.isNullOrBlank()) {
            onText("curl: no URL specified (try 'curl --help')\n")
            return@withContext 2
        }

        val url = if (rawUrl.startsWith("http://", ignoreCase = true) ||
            rawUrl.startsWith("https://", ignoreCase = true)
        ) {
            rawUrl
        } else {
            "https://$rawUrl"
        }

        val httpMethod = when {
            method != null -> method
            headOnly -> "HEAD"
            bodyData != null -> "POST"
            else -> "GET"
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        headers.forEach { (k, v) -> requestBuilder.header(k, v) }

        val contentType = headers.firstOrNull { it.first.equals("Content-Type", ignoreCase = true) }?.second
            ?: "application/x-www-form-urlencoded"
        val reqBody = when {
            httpMethod == "GET" || httpMethod == "HEAD" -> null
            bodyData != null -> bodyData.toRequestBody(contentType.toMediaTypeOrNull())
            else -> ByteArray(0).toRequestBody(null)
        }
        requestBuilder.method(httpMethod, reqBody)

        val client = baseClient.newBuilder()
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()

        val call = client.newCall(requestBuilder.build())
        try {
            if (verbose) {
                onText("> $httpMethod $url\n> User-Agent: $userAgent\n")
                headers.forEach { (k, v) -> onText("> $k: $v\n") }
                onText(">\n")
            }

            call.execute().use { resp ->
                coroutineContext.ensureActive()

                val statusLine = "${resp.protocol.toString().uppercase(Locale.US)} ${resp.code} ${resp.message}\n"
                if (headOnly || includeHeaders || verbose) {
                    val prefix = if (verbose) "< " else ""
                    onText("$prefix$statusLine")
                    resp.headers.forEach { (k, v) ->
                        onText("$prefix$k: $v\n")
                    }
                    if (!headOnly && (includeHeaders || verbose)) onText("\n")
                }

                if (failOnHttpError && !resp.isSuccessful) {
                    if (!silent || showError) {
                        onText("curl: (22) The requested URL returned error: ${resp.code} ${resp.message}\n")
                    }
                    return@withContext 22
                }

                if (headOnly) {
                    return@withContext 0
                }

                val targetFile: File? = when {
                    outputPath != null -> resolveLocalFile(outputPath, currentDir)
                    remoteName -> {
                        val rawLeaf = url
                            .substringBefore('?')
                            .substringBefore('#')
                            .substringAfterLast('/')
                            .replace('\\', '_')
                        val safeName = if (
                            rawLeaf.isBlank() ||
                            rawLeaf == "." ||
                            rawLeaf == ".." ||
                            rawLeaf.startsWith(".") ||
                            rawLeaf.contains('/')
                        ) {
                            "index.html"
                        } else {
                            rawLeaf
                        }
                        File(currentDir, safeName)
                    }
                    else -> null
                }

                val body = resp.body ?: return@withContext 0
                if (targetFile != null) {
                    targetFile.parentFile?.mkdirs()
                    var bytes = 0L
                    FileOutputStream(targetFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        val input = body.byteStream()
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            bytes += read
                        }
                    }
                    if (!silent) {
                        onText("Saved ${targetFile.name} (${formatBytes(bytes)})\n")
                    }
                } else {
                    val text = body.string()
                    if (text.length > MAX_INLINE_OUTPUT_BYTES) {
                        onText(text.substring(0, MAX_INLINE_OUTPUT_BYTES))
                        onText("\n\u001B[2m… output truncated at 64 KB (use -o <file> to save the full response)\u001B[0m\n")
                    } else {
                        onText(if (text.isEmpty() || text.endsWith("\n")) text else "$text\n")
                    }
                }
            }
            0
        } catch (ce: kotlinx.coroutines.CancellationException) {
            call.cancel()
            throw ce
        } catch (t: Throwable) {
            call.cancel()
            if (!silent || showError) {
                onText("curl: (${t.javaClass.simpleName}) ${t.message ?: "Request failed"}\n")
            }
            1
        }
    }

    private fun resolveLocalFile(raw: String, currentDir: File): File = when {
        raw.startsWith("~/") -> File(homeDir, raw.removePrefix("~/"))
        raw.startsWith("/") -> File(raw)
        else -> File(currentDir, raw)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f kB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun helpText(): String = """
        DebTerm built-in curl (OkHttp HTTPS)
        curl <url> — Fetch URL body
        curl -I <url> — Headers only (HEAD)
        curl -L <url> — Follow redirects
        curl -s <url> — Silent mode
        curl -o <file> <url> — Save to file
        curl -O <url> — Save with remote filename
        curl -X <METHOD> -d <data> <url> — Send request
        curl -H "Key: Val" <url> — Custom header
        curl -v / -f / -i <url> — Verbose / fail / include headers
    """.trimIndent() + "\n"

    companion object {
        private const val MAX_INLINE_OUTPUT_BYTES = 64 * 1024
    }
}
