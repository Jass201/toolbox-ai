package com.toolboxai.app.engine.ops

import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.num
import com.toolboxai.app.engine.oBool
import com.toolboxai.app.engine.oNum
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.oText
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pBool
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pFile
import com.toolboxai.app.engine.pNum
import com.toolboxai.app.engine.pText
import com.toolboxai.app.engine.txt
import com.toolboxai.app.engine.FileIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt

/** Pure text transforms, separated so they can be unit tested on the JVM. */
object DevFunctions {
    private val pretty2 = Json { prettyPrint = true; prettyPrintIndent = "  " }
    private val pretty4 = Json { prettyPrint = true; prettyPrintIndent = "    " }
    private val compact = Json { prettyPrint = false }

    fun parseJson(s: String): JsonElement = try { Json.parseToJsonElement(s) } catch (e: Exception) {
        throw OperationException("Invalid JSON: ${e.message?.lineSequence()?.firstOrNull()}")
    }

    fun formatJson(s: String, style: String): String {
        val el = parseJson(s)
        return when (style) {
            "minify" -> compact.encodeToString(JsonElement.serializer(), el)
            "4 spaces" -> pretty4.encodeToString(JsonElement.serializer(), el)
            else -> pretty2.encodeToString(JsonElement.serializer(), el)
        }
    }

    fun validateXml(s: String): String? = try {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // XXE hardening
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            isExpandEntityReferences = false
        }
        f.newDocumentBuilder().apply { setErrorHandler(null) }.parse(s.byteInputStream())
        null
    } catch (e: Exception) { e.message ?: "Invalid XML" }

    /** Tokenizer-based pretty printer: keeps text, comments and CDATA intact; short text stays inline. */
    fun formatXml(s: String, indent: String = "  "): String {
        validateXml(s)?.let { throw OperationException("Invalid XML: $it") }
        val tokens = Regex("(<!\\[CDATA\\[.*?]]>|<!--.*?-->|<[^>]+>|[^<]+)", RegexOption.DOT_MATCHES_ALL).findAll(s).map { it.value }
        val sb = StringBuilder()
        var depth = 0
        var lastWasOpen = false
        var text: String? = null
        fun pad() = indent.repeat(depth.coerceAtLeast(0))
        for (t in tokens) {
            if (t.isBlank()) continue
            if (!t.startsWith("<")) {
                if (lastWasOpen && text == null) text = t.trim() else sb.append(pad()).append(t.trim()).append('\n')
                continue
            }
            if (t.startsWith("</")) {
                depth--
                if (lastWasOpen) sb.append(text ?: "").append(t).append('\n') else sb.append(pad()).append(t).append('\n')
                lastWasOpen = false; text = null
                continue
            }
            if (lastWasOpen) { sb.append('\n'); text?.let { sb.append(pad()).append(it).append('\n') } }
            lastWasOpen = false; text = null
            if (t.startsWith("<?") || t.startsWith("<!") || t.endsWith("/>")) sb.append(pad()).append(t).append('\n')
            else { sb.append(pad()).append(t); depth++; lastWasOpen = true }
        }
        return sb.toString().trimEnd() + "\n"
    }

    fun base64(text: String, decode: Boolean, urlSafe: Boolean): String =
        if (decode) {
            val clean = text.trim().replace("\n", "").replace("\r", "")
            val dec = if (urlSafe || clean.contains('-') || clean.contains('_')) Base64.getUrlDecoder() else Base64.getDecoder()
            try { String(dec.decode(clean), Charsets.UTF_8) } catch (e: IllegalArgumentException) { throw OperationException("Not valid Base64") }
        } else {
            val enc = if (urlSafe) Base64.getUrlEncoder().withoutPadding() else Base64.getEncoder()
            enc.encodeToString(text.toByteArray(Charsets.UTF_8))
        }

    fun url(text: String, decode: Boolean): String =
        if (decode) URLDecoder.decode(text, "UTF-8") else URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    fun hash(bytes: ByteArray, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }

    data class Jwt(val header: String, val payload: String, val claims: List<Pair<String, String>>)

    fun decodeJwt(token: String): Jwt {
        val parts = token.trim().removePrefix("Bearer ").split('.')
        if (parts.size < 2) throw OperationException("A JWT has three dot-separated parts")
        fun dec(p: String) = try { String(Base64.getUrlDecoder().decode(p.padEnd((p.length + 3) / 4 * 4, '=')), Charsets.UTF_8) }
            catch (e: Exception) { throw OperationException("Malformed JWT segment") }
        val h = formatJson(dec(parts[0]), "2 spaces")
        val pRaw = dec(parts[1])
        val p = formatJson(pRaw, "2 spaces")
        val obj = parseJson(pRaw) as? JsonObject
        val claims = mutableListOf<Pair<String, String>>()
        listOf("iat", "nbf", "exp").forEach { k ->
            obj?.get(k)?.jsonPrimitive?.longOrNull?.let { claims += k to Instant.ofEpochSecond(it).toString() }
        }
        obj?.get("exp")?.jsonPrimitive?.longOrNull?.let {
            claims += "status" to if (Instant.ofEpochSecond(it).isBefore(Instant.now())) "expired" else "not expired"
        }
        return Jwt(h, p, claims)
    }

    fun regex(pattern: String, input: String, ignoreCase: Boolean, multiline: Boolean): List<List<String>> {
        val opts = buildSet { if (ignoreCase) add(RegexOption.IGNORE_CASE); if (multiline) add(RegexOption.MULTILINE) }
        val re = try { Regex(pattern, opts) } catch (e: Exception) { throw OperationException("Invalid pattern: ${e.message}") }
        return re.findAll(input).take(1000).mapIndexed { i, m ->
            listOf((i + 1).toString(), m.value, "${m.range.first}–${m.range.last + 1}", m.groupValues.drop(1).joinToString(" | "))
        }.toList()
    }

    fun timestamp(input: String, zone: String): List<List<String>> {
        val z = runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.of("UTC"))
        val t = input.trim()
        val instant: Instant = when {
            t.isEmpty() || t == "now" -> Instant.now()
            t.matches(Regex("-?\\d{1,11}")) -> Instant.ofEpochSecond(t.toLong())
            t.matches(Regex("-?\\d{12,16}")) -> Instant.ofEpochMilli(t.toLong())
            else -> runCatching { Instant.parse(t) }
                .recoverCatching { ZonedDateTime.parse(t).toInstant() }
                .recoverCatching { LocalDateTime.parse(t.replace(' ', 'T')).atZone(z).toInstant() }
                .getOrElse { throw OperationException("Use Unix seconds, milliseconds or an ISO-8601 date") }
        }
        val zdt = instant.atZone(z)
        return listOf(
            listOf("Unix seconds", instant.epochSecond.toString()),
            listOf("Unix milliseconds", instant.toEpochMilli().toString()),
            listOf("ISO-8601 (UTC)", instant.toString()),
            listOf("Local ($z)", zdt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx"))),
            listOf("RFC 1123", zdt.format(DateTimeFormatter.RFC_1123_DATE_TIME)),
        )
    }

    fun color(input: String): List<List<String>> {
        val s = input.trim().lowercase()
        val (r, g, b) = when {
            s.startsWith("#") || s.matches(Regex("[0-9a-f]{3}|[0-9a-f]{6}")) -> {
                var h = s.removePrefix("#")
                if (h.length == 3) h = h.map { "$it$it" }.joinToString("")
                if (h.length != 6) throw OperationException("Hex colours have 3 or 6 digits")
                Triple(h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
            }
            s.startsWith("rgb") -> Regex("\\d+").findAll(s).map { it.value.toInt().coerceIn(0, 255) }.toList()
                .takeIf { it.size >= 3 }?.let { Triple(it[0], it[1], it[2]) } ?: throw OperationException("rgb() needs three values")
            s.startsWith("hsl") -> {
                val v = Regex("[\\d.]+").findAll(s).map { it.value.toDouble() }.toList()
                if (v.size < 3) throw OperationException("hsl() needs three values")
                hslToRgb(v[0], v[1] / 100, v[2] / 100)
            }
            else -> throw OperationException("Enter #hex, rgb(r,g,b) or hsl(h,s%,l%)")
        }
        val (h, sat, l) = rgbToHsl(r, g, b)
        return listOf(
            listOf("HEX", "#%02X%02X%02X".format(r, g, b)),
            listOf("RGB", "rgb($r, $g, $b)"),
            listOf("HSL", "hsl(${h.roundToInt()}, ${(sat * 100).roundToInt()}%, ${(l * 100).roundToInt()}%)"),
            listOf("Android", "0xFF%02X%02X%02X".format(r, g, b)),
        )
    }

    fun rgbToHsl(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
        val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
        val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf); val l = (max + min) / 2
        if (max == min) return Triple(0.0, 0.0, l)
        val d = max - min
        val s = if (l > 0.5) d / (2 - max - min) else d / (max + min)
        val h = when (max) { rf -> (gf - bf) / d + (if (gf < bf) 6 else 0); gf -> (bf - rf) / d + 2; else -> (rf - gf) / d + 4 } * 60
        return Triple(h, s, l)
    }

    fun hslToRgb(h: Double, s: Double, l: Double): Triple<Int, Int, Int> {
        val c = (1 - kotlin.math.abs(2 * l - 1)) * s
        val x = c * (1 - kotlin.math.abs((h / 60) % 2 - 1))
        val m = l - c / 2
        val (r, g, b) = when ((h % 360 / 60).toInt()) {
            0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        return Triple(((r + m) * 255).roundToInt(), ((g + m) * 255).roundToInt(), ((b + m) * 255).roundToInt())
    }

    fun markdownToHtml(md: String): String {
        val parser = Parser.builder().build()
        // escapeHtml: raw HTML in markdown is shown as text, not executed
        return HtmlRenderer.builder().escapeHtml(true).build().render(parser.parse(md))
    }

    fun formatCss(css: String): String {
        val noComments = css.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        val sb = StringBuilder(); var depth = 0
        var buf = StringBuilder()
        fun ind() = "  ".repeat(depth)
        for (ch in noComments) {
            when (ch) {
                '{' -> { sb.append(ind()).append(buf.toString().trim().replace(Regex("\\s+"), " ")).append(" {\n"); buf = StringBuilder(); depth++ }
                ';' -> { val d = buf.toString().trim(); if (d.isNotEmpty()) sb.append(ind()).append(normalizeDecl(d)).append(";\n"); buf = StringBuilder() }
                '}' -> { val d = buf.toString().trim(); if (d.isNotEmpty()) sb.append(ind()).append(normalizeDecl(d)).append(";\n"); buf = StringBuilder(); depth = (depth - 1).coerceAtLeast(0); sb.append(ind()).append("}\n\n") }
                else -> buf.append(ch)
            }
        }
        if (buf.isNotBlank()) sb.append(buf.toString().trim())
        return sb.toString().trimEnd() + "\n"
    }

    private fun normalizeDecl(d: String): String {
        val i = d.indexOf(':')
        return if (i < 0) d else d.substring(0, i).trim() + ": " + d.substring(i + 1).trim().replace(Regex("\\s+"), " ")
    }

    fun changeCase(text: String, mode: String): String = when (mode) {
        "UPPER" -> text.uppercase()
        "lower" -> text.lowercase()
        "Title Case" -> text.split(Regex("(?<=\\s)|(?=\\s)")).joinToString("") { w -> w.lowercase().replaceFirstChar { it.titlecase() } }
        "camelCase" -> words(text).mapIndexed { i, w -> if (i == 0) w.lowercase() else w.lowercase().replaceFirstChar { it.uppercase() } }.joinToString("")
        "snake_case" -> words(text).joinToString("_") { it.lowercase() }
        "kebab-case" -> words(text).joinToString("-") { it.lowercase() }
        else -> text
    }

    private fun words(t: String) = t.replace(Regex("([a-z])([A-Z])"), "$1 $2").split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
}

object DevOps {
    val all = listOf(
        op("dev.json_format", "Format JSON", "Developer", "Pretty-print or minify JSON",
            listOf(pText("text", "JSON"), pChoice("style", listOf("2 spaces", "4 spaces", "minify"), "Style")), listOf(oText())) {
            mapOf("result" to txt(DevFunctions.formatJson(it.text("text"), it.text("style"))))
        },
        op("dev.json_validate", "Validate JSON", "Developer", "Check whether text is valid JSON",
            listOf(pText("text", "JSON")), listOf(oBool("valid", "Valid"), oText("message", "Message"))) {
            val r = runCatching { DevFunctions.parseJson(it.text("text")) }
            mapOf("valid" to Value.Bool(r.isSuccess), "message" to txt(r.exceptionOrNull()?.message ?: "Valid JSON"))
        },
        op("dev.xml_format", "Format XML", "Developer", "Pretty-print XML",
            listOf(pText("text", "XML")), listOf(oText())) { mapOf("result" to txt(DevFunctions.formatXml(it.text("text")))) },
        op("dev.xml_validate", "Validate XML", "Developer", "Check XML well-formedness (DTDs disabled)",
            listOf(pText("text", "XML")), listOf(oBool("valid", "Valid"), oText("message", "Message"))) {
            val err = DevFunctions.validateXml(it.text("text"))
            mapOf("valid" to Value.Bool(err == null), "message" to txt(err ?: "Well-formed XML"))
        },
        op("dev.base64", "Base64", "Developer", "Encode or decode Base64 (UTF-8)",
            listOf(pText("text", "Text"), pChoice("mode", listOf("encode", "decode"), "Mode"), pBool("urlSafe", "URL-safe")), listOf(oText())) {
            mapOf("result" to txt(DevFunctions.base64(it.text("text"), it.text("mode") == "decode", it.bool("urlSafe"))))
        },
        op("dev.url", "URL encode/decode", "Developer", "Percent-encode or decode text",
            listOf(pText("text", "Text"), pChoice("mode", listOf("encode", "decode"), "Mode")), listOf(oText())) {
            mapOf("result" to txt(DevFunctions.url(it.text("text"), it.text("mode") == "decode")))
        },
        op("dev.jwt_decode", "Decode JWT", "Developer", "Show JWT header, payload and time claims. Does not verify the signature.",
            listOf(pText("token", "Token")), listOf(oText("header", "Header"), oText("payload", "Payload"), oTable("claims", "Time claims"))) {
            val j = DevFunctions.decodeJwt(it.text("token"))
            mapOf("header" to txt(j.header), "payload" to txt(j.payload),
                "claims" to Value.Table(listOf("Claim", "Value"), j.claims.map { c -> listOf(c.first, c.second) }))
        },
        op("dev.regex", "Regex tester", "Developer", "Find all matches of a regular expression",
            listOf(pText("pattern", "Pattern"), pText("text", "Test text"), pBool("ignoreCase", "Ignore case"), pBool("multiline", "Multiline")),
            listOf(oNum("count", "Matches"), oTable("matches", "Matches"))) {
            val rows = DevFunctions.regex(it.text("pattern"), it.text("text"), it.bool("ignoreCase"), it.bool("multiline"))
            mapOf("count" to num(rows.size.toDouble()), "matches" to Value.Table(listOf("#", "Match", "Range", "Groups"), rows))
        },
        op("dev.hash", "Hash text", "Developer", "MD5 / SHA hashes of UTF-8 text",
            listOf(pText("text", "Text"), pChoice("algorithm", listOf("SHA-256", "SHA-1", "SHA-512", "MD5"), "Algorithm")), listOf(oText())) {
            mapOf("result" to txt(DevFunctions.hash(it.text("text").toByteArray(), it.text("algorithm"))))
        },
        op("dev.hash_file", "Hash file", "Developer", "Checksum of a selected file",
            listOf(pFile("file", "File"), pChoice("algorithm", listOf("SHA-256", "SHA-1", "SHA-512", "MD5"), "Algorithm")), listOf(oText()),
            setOf(Capability.READ_FILES)) { a ->
            val md = java.security.MessageDigest.getInstance(a.text("algorithm"))
            FileIO.open(app, a.file("file")).use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
            mapOf("result" to txt(md.digest().joinToString("") { "%02x".format(it) }))
        },
        op("dev.uuid", "UUID generator", "Developer", "Random (v4) UUIDs",
            listOf(pNum("count", "How many", default = "1", min = 1.0, max = 500.0), pBool("uppercase", "Uppercase")), listOf(oText())) {
            val list = (1..it.int("count")).map { UUID.randomUUID().toString() }.map { u -> if (it.bool("uppercase")) u.uppercase() else u }
            mapOf("result" to txt(list.joinToString("\n")))
        },
        op("dev.timestamp", "Timestamp converter", "Developer", "Convert Unix time and dates",
            listOf(pText("input", "Timestamp or date", required = false, default = "now"), pText("zone", "Time zone", required = false, default = "UTC")),
            listOf(oTable())) {
            mapOf("table" to Value.Table(listOf("Format", "Value"), DevFunctions.timestamp(it.text("input"), it.text("zone").ifBlank { ZoneId.systemDefault().id })))
        },
        op("dev.color", "Color converter", "Developer", "Convert HEX, RGB and HSL",
            listOf(pText("color", "Colour")), listOf(oTable())) {
            mapOf("table" to Value.Table(listOf("Format", "Value"), DevFunctions.color(it.text("color"))))
        },
        op("dev.markdown_html", "Markdown to HTML", "Developer", "Render Markdown (CommonMark) to HTML",
            listOf(pText("text", "Markdown")), listOf(oText("html", "HTML"))) {
            mapOf("html" to txt(DevFunctions.markdownToHtml(it.text("text"))))
        },
        op("dev.css_format", "Format CSS", "Developer", "Re-indent CSS",
            listOf(pText("text", "CSS")), listOf(oText())) { mapOf("result" to txt(DevFunctions.formatCss(it.text("text")))) },
        op("text.case", "Change case", "Utilities", "UPPER, lower, Title, camel, snake, kebab",
            listOf(pText("text", "Text"), pChoice("mode", listOf("UPPER", "lower", "Title Case", "camelCase", "snake_case", "kebab-case"), "Case")),
            listOf(oText())) { mapOf("result" to txt(DevFunctions.changeCase(it.text("text"), it.text("mode")))) },
        op("text.stats", "Text statistics", "Utilities", "Characters, words, lines, reading time",
            listOf(pText("text", "Text")), listOf(oTable())) {
            val t = it.text("text"); val words = t.split(Regex("\\s+")).count { w -> w.isNotBlank() }
            mapOf("table" to Value.Table(listOf("Metric", "Value"), listOf(
                listOf("Characters", t.length.toString()), listOf("Characters (no spaces)", t.count { c -> !c.isWhitespace() }.toString()),
                listOf("Words", words.toString()), listOf("Lines", if (t.isEmpty()) "0" else t.lines().size.toString()),
                listOf("Reading time", "${(words / 230.0).let { m -> if (m < 1) "<1" else m.roundToInt().toString() }} min"))))
        },
        op("text.join", "Join text", "Utilities", "Combine two texts with a separator",
            listOf(pText("a", "First"), pText("b", "Second", required = false), pText("separator", "Separator", required = false, default = " ")),
            listOf(oText())) { mapOf("result" to txt(it.text("a") + it.text("separator") + it.text("b"))) },
        op("net.http", "API request", "Developer", "Send an HTTP request and inspect the response",
            listOf(pChoice("method", listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"), "Method"), pText("url", "URL"),
                pText("headers", "Headers (Name: value per line)", required = false), pText("body", "Body", required = false),
                pText("contentType", "Content type", required = false, default = "application/json")),
            listOf(oNum("status", "Status"), oText("headers", "Response headers"), oText("body", "Response body"), oNum("ms", "Time (ms)")),
            setOf(Capability.NETWORK)) { a ->
            require(Capability.NETWORK)
            val url = a.text("url").trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw OperationException("URL must start with http:// or https://")
            val hb = Headers.Builder()
            a.text("headers").lines().filter { it.contains(':') }.forEach { l -> hb.add(l.substringBefore(':').trim(), l.substringAfter(':').trim()) }
            val method = a.text("method")
            val body = if (method in setOf("POST", "PUT", "PATCH")) a.text("body").toRequestBody(a.text("contentType").ifBlank { "text/plain" }.toMediaTypeOrNull()) else null
            val req = Request.Builder().url(url).headers(hb.build()).method(method, body).build()
            val t0 = System.nanoTime()
            http.newCall(req).execute().use { r ->
                val text = r.body?.let { b -> b.source().let { s -> s.request(1_000_000); s.buffer.clone().readUtf8() } } ?: ""
                val shown = runCatching { DevFunctions.formatJson(text, "2 spaces") }.getOrDefault(text)
                mapOf("status" to num(r.code.toDouble()), "headers" to txt(r.headers.toString()), "body" to txt(shown.take(1_000_000)),
                    "ms" to num(((System.nanoTime() - t0) / 1_000_000).toDouble()))
            }
        },
    )
}

@Suppress("unused") private fun JsonElement.str() = (this as? JsonPrimitive)?.content
