package com.toolboxai.app.engine.ops

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.oFiles
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.oText
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pBool
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pFiles
import com.toolboxai.app.engine.pImages
import com.toolboxai.app.engine.pNum
import com.toolboxai.app.engine.pText
import com.toolboxai.app.engine.txt
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { c ->
    addOnSuccessListener { c.resume(it) }
    addOnFailureListener { c.resumeWithException(it) }
    addOnCanceledListener { c.cancel() }
}

object ImageIO {
    const val MAX_SIDE = 8192

    fun bounds(ctx: Context, uri: Uri): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        FileIO.open(ctx, uri).use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) throw OperationException("${FileIO.info(ctx, uri).name} is not a supported image")
        return o.outWidth to o.outHeight
    }

    /** Decodes with subsampling so the longest side is <= [maxSide], applying EXIF rotation. */
    fun decode(ctx: Context, uri: Uri, maxSide: Int = MAX_SIDE): Bitmap {
        val (w, h) = bounds(ctx, uri)
        var sample = 1
        while (max(w, h) / sample > maxSide * 2) sample *= 2
        val bmp = FileIO.open(ctx, uri).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: throw OperationException("Could not decode image")
        val orientation = runCatching { FileIO.open(ctx, uri).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } }
            .getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
        }
        var out = if (m.isIdentity) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (max(out.width, out.height) > maxSide) out = scaleToFit(out, maxSide, maxSide)
        return out
    }

    fun scaleToFit(b: Bitmap, maxW: Int, maxH: Int): Bitmap {
        val s = minOf(maxW.toFloat() / b.width, maxH.toFloat() / b.height, 1f)
        return if (s >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * s).roundToInt().coerceAtLeast(1), (b.height * s).roundToInt().coerceAtLeast(1), true)
    }

    fun format(name: String): Pair<Bitmap.CompressFormat, String> = when (name.lowercase()) {
        "png" -> Bitmap.CompressFormat.PNG to "png"
        "webp" -> (if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP) to "webp"
        else -> Bitmap.CompressFormat.JPEG to "jpg"
    }

    fun save(ctx: OpContext, bmp: Bitmap, baseName: String, fmt: String, quality: Int): Uri {
        val (cf, ext) = format(fmt)
        val toWrite = if (cf == Bitmap.CompressFormat.JPEG && bmp.hasAlpha()) flatten(bmp) else bmp
        return ctx.outputs.write("$baseName.$ext") { toWrite.compress(cf, quality.coerceIn(1, 100), it) }
    }

    private fun flatten(b: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        return out
    }

    fun extOf(ctx: Context, uri: Uri) = FileIO.extension(FileIO.info(ctx, uri).name).let { if (it == "jpeg") "jpg" else it }
}

private suspend fun OpContext.eachImage(files: List<Uri>, block: suspend (Uri, String) -> Uri): Value.Files {
    require(Capability.READ_FILES)
    if (files.isEmpty()) throw OperationException("Select at least one image")
    if (files.size > limits.maxFiles) throw OperationException("At most ${limits.maxFiles} files per run")
    val out = mutableListOf<Uri>()
    files.forEachIndexed { i, u ->
        val info = FileIO.info(app, u)
        if (info.size > limits.maxFileBytes) throw OperationException("${info.name} is larger than the size limit")
        out += block(u, FileIO.baseName(info.name))
        progress((i + 1f) / files.size)
    }
    return Value.Files(out)
}

object ImageOps {
    private val fmtChoices = listOf("jpg", "png", "webp")

    val all = listOf(
        op("image.resize", "Resize images", "Images", "Scale images to fit a maximum width/height or by percentage",
            listOf(pImages("images", "Images"), pChoice("mode", listOf("fit within", "percentage"), "Mode"),
                pNum("width", "Max width / %", default = "1920", min = 1.0, max = 20000.0), pNum("height", "Max height", default = "1920", min = 1.0, max = 20000.0),
                pChoice("format", listOf("keep") + fmtChoices, "Output format"), pNum("quality", "Quality", default = "90", min = 1.0, max = 100.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base ->
                val b = ImageIO.decode(app, u)
                val r = if (a.text("mode") == "percentage") {
                    val p = a.num("width") / 100
                    Bitmap.createScaledBitmap(b, (b.width * p).roundToInt().coerceAtLeast(1), (b.height * p).roundToInt().coerceAtLeast(1), true)
                } else ImageIO.scaleToFit(b, a.int("width"), a.int("height"))
                val fmt = a.text("format").let { if (it == "keep") ImageIO.extOf(app, u) else it }
                ImageIO.save(this, r, "${base}_${r.width}x${r.height}", fmt, a.int("quality"))
            })
        },
        op("image.compress", "Compress images", "Images", "Re-encode images at a lower quality to reduce size",
            listOf(pImages("images", "Images"), pNum("quality", "Quality", default = "75", min = 1.0, max = 100.0), pChoice("format", listOf("jpg", "webp"), "Format"),
                pNum("maxSide", "Longest side (0 = keep)", default = "0", min = 0.0, max = 20000.0)),
            listOf(oFiles(), oTable("report", "Size report")), setOf(Capability.READ_FILES), heavy = true) { a ->
            val rows = mutableListOf<List<String>>()
            val files = eachImage(a.files("images")) { u, base ->
                var b = ImageIO.decode(app, u)
                if (a.int("maxSide") > 0) b = ImageIO.scaleToFit(b, a.int("maxSide"), a.int("maxSide"))
                val out = ImageIO.save(this, b, "${base}_compressed", a.text("format"), a.int("quality"))
                val before = FileIO.info(app, u).size; val after = FileIO.info(app, out).size
                rows += listOf(base, "${before / 1024} KB", "${after / 1024} KB", if (before > 0) "${100 - after * 100 / before}%" else "–")
                out
            }
            mapOf("files" to files, "report" to Value.Table(listOf("File", "Before", "After", "Saved"), rows))
        },
        op("image.rotate", "Rotate / flip", "Images", "Rotate by 90° steps or flip",
            listOf(pImages("images", "Images"), pChoice("rotation", listOf("90° right", "90° left", "180°", "flip horizontal", "flip vertical"), "Transform")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base ->
                val b = ImageIO.decode(app, u)
                val m = Matrix().apply {
                    when (a.text("rotation")) { "90° right" -> postRotate(90f); "90° left" -> postRotate(-90f); "180°" -> postRotate(180f); "flip horizontal" -> postScale(-1f, 1f); else -> postScale(1f, -1f) }
                }
                ImageIO.save(this, Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true), "${base}_rotated", ImageIO.extOf(app, u), 95)
            })
        },
        op("image.crop", "Crop images", "Images", "Crop to an aspect ratio (centred) or by percentage margins",
            listOf(pImages("images", "Images"), pChoice("ratio", listOf("1:1", "4:3", "3:2", "16:9", "9:16", "margins"), "Crop"),
                pNum("margin", "Margin % (for margins)", default = "10", min = 0.0, max = 45.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base ->
                val b = ImageIO.decode(app, u)
                val (x, y, w, h) = if (a.text("ratio") == "margins") {
                    val mx = (b.width * a.num("margin") / 100).toInt(); val my = (b.height * a.num("margin") / 100).toInt()
                    listOf(mx, my, b.width - 2 * mx, b.height - 2 * my)
                } else {
                    val (rw, rh) = a.text("ratio").split(":").map { it.toDouble() }
                    val target = rw / rh
                    if (b.width.toDouble() / b.height > target) { val w = (b.height * target).toInt(); listOf((b.width - w) / 2, 0, w, b.height) }
                    else { val h = (b.width / target).toInt(); listOf(0, (b.height - h) / 2, b.width, h) }
                }
                ImageIO.save(this, Bitmap.createBitmap(b, x, y, w.coerceAtLeast(1), h.coerceAtLeast(1)), "${base}_cropped", ImageIO.extOf(app, u), 95)
            })
        },
        op("image.convert", "Convert image format", "Images", "Convert between JPG, PNG and WEBP (SVG/GIF are read as their first frame)",
            listOf(pImages("images", "Images"), pChoice("format", fmtChoices, "Format"), pNum("quality", "Quality", default = "92", min = 1.0, max = 100.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base -> ImageIO.save(this, ImageIO.decode(app, u), base, a.text("format"), a.int("quality")) })
        },
        op("image.watermark", "Watermark", "Images", "Add a text watermark",
            listOf(pImages("images", "Images"), pText("text", "Watermark text"), pChoice("position", listOf("bottom right", "bottom left", "top right", "top left", "center", "tiled"), "Position"),
                pNum("opacity", "Opacity %", default = "40", min = 5.0, max = 100.0), pNum("size", "Text size % of width", default = "5", min = 1.0, max = 30.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base ->
                val b = ImageIO.decode(app, u).copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(b)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE; alpha = (a.num("opacity") * 2.55).toInt(); textSize = b.width * a.num("size").toFloat() / 100
                    typeface = Typeface.DEFAULT_BOLD; setShadowLayer(textSize / 10, 0f, 0f, Color.argb(alpha, 0, 0, 0))
                }
                val text = a.text("text"); val tw = p.measureText(text); val pad = b.width * 0.03f
                when (a.text("position")) {
                    "tiled" -> { c.save(); c.rotate(-30f, b.width / 2f, b.height / 2f)
                        var yy = -b.height.toFloat(); while (yy < b.height * 2) { var xx = -b.width.toFloat(); while (xx < b.width * 2) { c.drawText(text, xx, yy, p); xx += tw * 1.6f }; yy += p.textSize * 4 }
                        c.restore() }
                    "bottom left" -> c.drawText(text, pad, b.height - pad, p)
                    "top right" -> c.drawText(text, b.width - tw - pad, pad + p.textSize, p)
                    "top left" -> c.drawText(text, pad, pad + p.textSize, p)
                    "center" -> c.drawText(text, (b.width - tw) / 2, b.height / 2f, p)
                    else -> c.drawText(text, b.width - tw - pad, b.height - pad, p)
                }
                ImageIO.save(this, b, "${base}_watermarked", ImageIO.extOf(app, u), 92)
            })
        },
        op("image.metadata", "Image metadata", "Images", "Dimensions and EXIF data",
            listOf(pImages("images", "Image")), listOf(oTable()), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val u = a.file("images"); val (w, h) = ImageIO.bounds(app, u); val info = FileIO.info(app, u)
            val rows = mutableListOf(listOf("Name", info.name), listOf("Size", "${info.size / 1024} KB"), listOf("Dimensions", "$w × $h"), listOf("Type", info.mime ?: "?"))
            runCatching {
                FileIO.open(app, u).use { s ->
                    val e = ExifInterface(s)
                    listOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_F_NUMBER,
                        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
                        ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT)
                        .forEach { t -> e.getAttribute(t)?.let { v -> rows += listOf(t, v) } }
                    e.latLong?.let { ll -> rows += listOf("GPS", "%.5f, %.5f".format(ll[0], ll[1])) }
                }
            }
            mapOf("table" to Value.Table(listOf("Property", "Value"), rows))
        },
        op("image.strip_metadata", "Remove metadata", "Images", "Re-encode images without EXIF/GPS data",
            listOf(pImages("images", "Images")), listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base -> ImageIO.save(this, ImageIO.decode(app, u), "${base}_clean", ImageIO.extOf(app, u).let { if (it in fmtChoices) it else "jpg" }, 95) })
        },
        op("image.thumbnail", "Thumbnails", "Images", "Generate square or fitted thumbnails",
            listOf(pImages("images", "Images"), pNum("size", "Size (px)", default = "256", min = 16.0, max = 2048.0), pBool("square", "Square crop", "true")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            mapOf("files" to eachImage(a.files("images")) { u, base ->
                val s = a.int("size"); var b = ImageIO.decode(app, u, s * 4)
                if (a.bool("square")) { val m = minOf(b.width, b.height); b = Bitmap.createBitmap(b, (b.width - m) / 2, (b.height - m) / 2, m, m) }
                ImageIO.save(this, ImageIO.scaleToFit(b, s, s).let { if (a.bool("square")) Bitmap.createScaledBitmap(it, s, s, true) else it }, "${base}_thumb", "jpg", 85)
            })
        },
        op("image.ocr", "Extract text (OCR)", "Images", "On-device Latin-script text recognition (ML Kit)",
            listOf(pImages("images", "Images")), listOf(oText("text", "Text")), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val files = a.files("images")
            val sb = StringBuilder()
            try {
                files.forEachIndexed { i, u ->
                    val r = rec.process(InputImage.fromFilePath(app, u)).awaitTask()
                    if (files.size > 1) sb.append("--- ").append(FileIO.info(app, u).name).append(" ---\n")
                    sb.append(r.text).append("\n\n")
                    progress((i + 1f) / files.size)
                }
            } finally { rec.close() }
            mapOf("text" to txt(sb.toString().trim()))
        },
        op("files.rename_sequence", "Batch rename (copies)", "Utilities", "Copy files with sequential names, e.g. holiday_{n:3} → holiday_001. Originals are untouched.",
            listOf(pFiles("files", "Files"), pText("pattern", "Pattern ({name}, {n}, {n:3}, {ext})", default = "{name}_{n:3}"), pNum("start", "Start number", default = "1")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val files = a.files("files"); val out = mutableListOf<Uri>()
            files.forEachIndexed { i, u ->
                val info = FileIO.info(app, u); val n = a.int("start") + i
                val ext = FileIO.extension(info.name)
                var name = a.text("pattern").replace("{name}", FileIO.baseName(info.name)).replace("{ext}", ext)
                name = Regex("\\{n(?::(\\d+))?}").replace(name) { m -> m.groupValues[1].toIntOrNull()?.let { w -> n.toString().padStart(w, '0') } ?: n.toString() }
                if (ext.isNotEmpty() && !name.endsWith(".$ext")) name += ".$ext"
                out += outputs.write(name) { os -> FileIO.open(app, u).use { it.copyTo(os) } }
                progress((i + 1f) / files.size)
            }
            mapOf("files" to Value.Files(out))
        },
        op("dev.qr_generate", "QR code generator", "Developer", "Create a QR code PNG",
            listOf(pText("text", "Text or URL"), pNum("size", "Size (px)", default = "768", min = 128.0, max = 4096.0),
                pChoice("correction", listOf("M", "L", "Q", "H"), "Error correction")), listOf(oFiles("image", "QR code"))) { a ->
            val size = a.int("size")
            val m = QRCodeWriter().encode(a.text("text").ifEmpty { throw OperationException("Enter some text") }, BarcodeFormat.QR_CODE, size, size,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.valueOf(a.text("correction")), EncodeHintType.MARGIN to 2, EncodeHintType.CHARACTER_SET to "UTF-8"))
            val px = IntArray(size * size) { i -> if (m[i % size, i / size]) Color.BLACK else Color.WHITE }
            val bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
            mapOf("image" to Value.Files(listOf(outputs.write("qr_code.png") { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) })))
        },
    )
}
