package com.soorinote.ocr2txt

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var spinnerLanguage: Spinner
    private lateinit var cbSpreadMode: CheckBox
    private lateinit var previewView: PreviewView
    private lateinit var dragHandle: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var etPreviewText: EditText
    private lateinit var btnStartScan: Button
    private lateinit var btnUndoPage: Button
    private lateinit var btnEndScan: Button

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var recognizer: TextRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private var selectedLangCode = "ko"

    private var isScanning = false
    private var isCapturing = false
    private val scannedPages = mutableListOf<String>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "카메라 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spinnerLanguage = findViewById(R.id.spinnerLanguage)
        cbSpreadMode = findViewById(R.id.cbSpreadMode)
        previewView = findViewById(R.id.previewView)
        dragHandle = findViewById(R.id.dragHandle)
        tvStatus = findViewById(R.id.tvStatus)
        etPreviewText = findViewById(R.id.etPreviewText)
        btnStartScan = findViewById(R.id.btnStartScan)
        btnUndoPage = findViewById(R.id.btnUndoPage)
        btnEndScan = findViewById(R.id.btnEndScan)

        setupLanguageSpinner()
        setupDraggableDivider()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setupTouchCapture()

        btnStartScan.setOnClickListener {
            scannedPages.clear()
            isScanning = true
            isCapturing = false
            btnStartScan.isEnabled = false
            btnUndoPage.isEnabled = false
            btnEndScan.isEnabled = true
            etPreviewText.setText("")
            tvStatus.text = "스캔 활성화됨: 화면을 터치하면 촬영합니다 (0페이지)"
        }

        btnUndoPage.setOnClickListener {
            if (isCapturing) return@setOnClickListener
            syncPagesFromEditor()

            if (scannedPages.isNotEmpty()) {
                val removedIndex = scannedPages.size
                scannedPages.removeAt(scannedPages.lastIndex)
                renderPagesToEditor()
                btnUndoPage.isEnabled = scannedPages.isNotEmpty()
                tvStatus.text = "마지막 페이지(${removedIndex}페이지) 취소됨 | 현재 누적: ${scannedPages.size}페이지"
                Toast.makeText(this, "${removedIndex}페이지가 삭제되었습니다.", Toast.LENGTH_SHORT).show()
            } else {
                btnUndoPage.isEnabled = false
                tvStatus.text = "취소할 페이지가 없습니다 (0페이지)"
            }
        }

        btnEndScan.setOnClickListener {
            hideKeyboard()
            syncPagesFromEditor()

            if (scannedPages.isEmpty()) {
                isScanning = false
                btnStartScan.isEnabled = true
                btnUndoPage.isEnabled = false
                btnEndScan.isEnabled = false
                tvStatus.text = "저장할 텍스트가 없어 스캔이 종료되었습니다."
                return@setOnClickListener
            }
            showSaveOptionsDialog()
        }
    }

    // 경계 핸들(dragHandle)을 손가락으로 드래그하여 카메라와 텍스트 영역 비율 조절
    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableDivider() {
        var initialY = 0f
        var initialPreviewHeight = 0
        var initialEditorHeight = 0

        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = event.rawY
                    initialPreviewHeight = previewView.height
                    initialEditorHeight = etPreviewText.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val totalHeight = initialPreviewHeight + initialEditorHeight
                    if (totalHeight <= 0) return@setOnTouchListener true

                    val dy = (event.rawY - initialY).toInt()
                    val minHeight = (totalHeight * 0.15f).toInt()
                    val maxHeight = (totalHeight * 0.85f).toInt()

                    val newPreviewHeight = (initialPreviewHeight + dy).coerceIn(minHeight, maxHeight)
                    val newEditorHeight = totalHeight - newPreviewHeight

                    val totalWeight = 4.0f
                    val previewParams = previewView.layoutParams as LinearLayout.LayoutParams
                    val editorParams = etPreviewText.layoutParams as LinearLayout.LayoutParams

                    previewParams.weight = totalWeight * (newPreviewHeight.toFloat() / totalHeight)
                    editorParams.weight = totalWeight * (newEditorHeight.toFloat() / totalHeight)

                    previewView.layoutParams = previewParams
                    etPreviewText.layoutParams = editorParams
                    true
                }
                else -> false
            }
        }
    }

    // 들여쓰기 없는 연속 줄은 띄어쓰기(" ")로 이어 붙이고, 들여쓰기가 있는 새 문단만 줄바꿈(\n) 유지
    private fun formatOcrWithIndentation(visionText: Text): String {
        val result = StringBuilder()
        val sortedBlocks = visionText.textBlocks.sortedBy { it.boundingBox?.top ?: 0 }

        for (block in sortedBlocks) {
            val lines = block.lines.sortedBy { it.boundingBox?.top ?: 0 }
            if (lines.isEmpty()) continue

            // 블록 내 일반(들여쓰기 없는) 줄들의 왼쪽 여백 기준선 계산
            val baseLeft = lines.mapNotNull { it.boundingBox?.left }.minOrNull() ?: 0

            if (result.isNotEmpty()) {
                result.append("\n")
            }

            lines.forEachIndexed { index, line ->
                val cleanLine = line.text.trim()
                if (cleanLine.isEmpty()) return@forEachIndexed

                if (index == 0) {
                    result.append(cleanLine)
                } else {
                    val box = line.boundingBox
                    val lineHeight = (box?.height() ?: 30).coerceAtLeast(10)
                    val indentPx = (box?.left ?: baseLeft) - baseLeft

                    // 기준 여백보다 글자 높이의 0.6배 이상 안쪽으로 들어갔거나 선행 공백이 있으면 새 문단으로 판단
                    val hasIndentation = indentPx > (lineHeight * 0.6f) ||
                            line.text.startsWith(" ") ||
                            line.text.startsWith("\t") ||
                            line.text.startsWith("\u3000")

                    if (hasIndentation) {
                        result.append("\n").append(cleanLine)
                    } else {
                        // 영문 하이픈 줄바꿈(예: "beau-\ntiful")은 하이픈 제거 후 연결, 일반 줄은 띄어쓰기 1칸으로 연결
                        if (result.endsWith("-")) {
                            result.deleteCharAt(result.length - 1)
                            result.append(cleanLine)
                        } else {
                            result.append(" ").append(cleanLine)
                        }
                    }
                }
            }
        }

        return result.toString().trim()
    }

    private fun syncPagesFromEditor() {
        val rawText = etPreviewText.text.toString().trim()
        scannedPages.clear()
        if (rawText.isEmpty()) return

        val delimiterRegex = Regex("""(?m)^=== \[Page \d+\] ===\s*""")
        if (delimiterRegex.containsMatchIn(rawText)) {
            val parts = rawText.split(delimiterRegex)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            scannedPages.addAll(parts)
        } else {
            scannedPages.add(rawText)
        }
    }

    private fun renderPagesToEditor() {
        val formatted = scannedPages.mapIndexed { index, text ->
            "=== [Page ${index + 1}] ===\n$text"
        }.joinToString("\n\n")
        etPreviewText.setText(formatted)
        etPreviewText.setSelection(formatted.length)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etPreviewText.windowToken, 0)
        etPreviewText.clearFocus()
    }

    private fun setupLanguageSpinner() {
        val languages = listOf(
            "한국어 (+영어)",
            "영어 (Latin 전용)",
            "중국어 (간/번체)",
            "일본어 (한자/가나)"
        )
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, languages).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerLanguage.adapter = adapter

        spinnerLanguage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val oldRecognizer = recognizer
                recognizer = when (position) {
                    0 -> {
                        selectedLangCode = "ko"
                        TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                    }
                    1 -> {
                        selectedLangCode = "en"
                        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    }
                    2 -> {
                        selectedLangCode = "zh"
                        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                    }
                    else -> {
                        selectedLangCode = "ja"
                        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                    }
                }
                if (!isCapturing) {
                    oldRecognizer.close()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .build()

            cameraProvider.unbindAll()
            camera = cameraProvider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                imageCapture
            )
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchCapture() {
        previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                if (etPreviewText.hasFocus()) {
                    hideKeyboard()
                }

                if (!isScanning) {
                    Toast.makeText(this, "먼저 하단의 [스캔 시작] 버튼을 눌러주세요.", Toast.LENGTH_SHORT).show()
                    return@setOnTouchListener true
                }
                if (isCapturing) return@setOnTouchListener true

                val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point).build()
                camera?.cameraControl?.startFocusAndMetering(action)

                captureAndRunOcr()
            }
            true
        }
    }

    private fun captureAndRunOcr() {
        val capture = imageCapture ?: return
        val isSpread = cbSpreadMode.isChecked
        isCapturing = true
        tvStatus.text = if (isSpread) "촬영 후 양면(좌·우) 분할 인식 중..." else "촬영 및 텍스트 인식 중..."

        syncPagesFromEditor()

        capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(imageProxy: ImageProxy) {
                val rotationDegrees = imageProxy.imageInfo.rotationDegrees
                val rawBitmap = imageProxy.toBitmap()
                imageProxy.close()

                val uprightBitmap = rotateBitmapIfNeeded(rawBitmap, rotationDegrees)

                val bitmapsToProcess: List<Bitmap> = if (isSpread) {
                    val halfWidth = uprightBitmap.width / 2
                    val height = uprightBitmap.height
                    val leftBitmap = Bitmap.createBitmap(uprightBitmap, 0, 0, halfWidth, height)
                    val rightBitmap = Bitmap.createBitmap(uprightBitmap, halfWidth, 0, uprightBitmap.width - halfWidth, height)
                    uprightBitmap.recycle()
                    listOf(leftBitmap, rightBitmap)
                } else {
                    listOf(uprightBitmap)
                }

                val newlyExtracted = mutableListOf<String>()
                processBitmapsSequentially(bitmapsToProcess, 0, newlyExtracted) {
                    runOnUiThread {
                        if (newlyExtracted.isNotEmpty()) {
                            scannedPages.addAll(newlyExtracted)
                            renderPagesToEditor()
                            btnUndoPage.isEnabled = scannedPages.isNotEmpty()
                            tvStatus.text = "인식 완료 (+${newlyExtracted.size}페이지) | 누적: ${scannedPages.size}페이지"
                        } else {
                            tvStatus.text = "인식된 글자가 없습니다. 다시 터치하세요 (누적: ${scannedPages.size}페이지)"
                        }
                        isCapturing = false
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                isCapturing = false
                runOnUiThread {
                    tvStatus.text = "촬영 실패: ${exception.message}"
                }
            }
        })
    }

    private fun rotateBitmapIfNeeded(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) {
            bitmap.recycle()
        }
        return rotated
    }

    private fun processBitmapsSequentially(
        bitmaps: List<Bitmap>,
        index: Int,
        results: MutableList<String>,
        onAllFinished: () -> Unit
    ) {
        if (index >= bitmaps.size) {
            onAllFinished()
            return
        }

        val currentBitmap = bitmaps[index]
        val inputImage = InputImage.fromBitmap(currentBitmap, 0)

        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val formattedText = formatOcrWithIndentation(visionText)
                if (formattedText.isNotEmpty()) {
                    results.add(formattedText)
                }
            }
            .addOnCompleteListener {
                currentBitmap.recycle()
                processBitmapsSequentially(bitmaps, index + 1, results, onAllFinished)
            }
    }

    private fun showSaveOptionsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 40, 60, 20)
        }

        val defaultTitle = "스캔북_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        val etBookTitle = EditText(this).apply {
            hint = "책 제목을 입력하세요"
            setText(defaultTitle)
            setSingleLine(true)
        }

        val cbTxt = CheckBox(this).apply {
            text = "TXT 파일로 저장 (.txt)"
            isChecked = true
        }

        val cbEpub = CheckBox(this).apply {
            text = "EPUB 전자책으로 저장 (.epub)"
            isChecked = true
        }

        container.addView(etBookTitle)
        container.addView(cbTxt)
        container.addView(cbEpub)

        AlertDialog.Builder(this)
            .setTitle("저장 설정 (총 ${scannedPages.size}페이지)")
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                val rawTitle = etBookTitle.text.toString().trim().ifEmpty { defaultTitle }
                val safeFileName = rawTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_")

                val saveTxt = cbTxt.isChecked
                val saveEpub = cbEpub.isChecked

                if (!saveTxt && !saveEpub) {
                    Toast.makeText(this, "최소 하나의 파일 형식(TXT 또는 EPUB)을 선택하세요.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                if (saveTxt) saveAsTxt("$safeFileName.txt", rawTitle, scannedPages)
                if (saveEpub) saveAsEpub("$safeFileName.epub", rawTitle, scannedPages)

                isScanning = false
                btnStartScan.isEnabled = true
                btnUndoPage.isEnabled = false
                btnEndScan.isEnabled = false

                val savedTypes = listOfNotNull(
                    if (saveTxt) "TXT" else null,
                    if (saveEpub) "EPUB" else null
                ).joinToString(", ")

                tvStatus.text = "저장 완료: Download/$safeFileName ($savedTypes)"
                Toast.makeText(this, "다운로드 폴더에 [$rawTitle] 저장 완료", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("계속 스캔", null)
            .show()
    }

    private fun saveAsTxt(fileName: String, bookTitle: String, pages: List<String>) {
        val header = "제목: $bookTitle\n총 페이지: ${pages.size}\n==============================\n\n"
        val body = pages.mapIndexed { idx, content ->
            "[Page ${idx + 1}]\n$content"
        }.joinToString("\n\n")

        createDownloadOutputStream(fileName, "text/plain")?.use { out ->
            out.write((header + body).toByteArray(Charsets.UTF_8))
        }
    }

    private fun saveAsEpub(fileName: String, bookTitle: String, pages: List<String>) {
        val bookUuid = UUID.randomUUID().toString()
        val escapedTitle = escapeXml(bookTitle)
        val isoDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val modifiedDate = isoDateFormat.format(Date())

        createDownloadOutputStream(fileName, "application/epub+zip")?.use { out ->
            ZipOutputStream(out).use { zip ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                }
                zip.putNextEntry(mimeEntry)
                zip.write(mimeBytes)
                zip.closeEntry()

                val containerXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">\n" +
                        "  <rootfiles>\n" +
                        "    <rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/>\n" +
                        "  </rootfiles>\n" +
                        "</container>"
                addZipTextEntry(zip, "META-INF/container.xml", containerXml)

                val manifestBuilder = StringBuilder()
                val spineBuilder = StringBuilder()
                val ncxNavMapBuilder = StringBuilder()
                val navLiBuilder = StringBuilder()

                pages.forEachIndexed { index, rawText ->
                    val pageNum = index + 1
                    val xhtmlName = "page_$pageNum.xhtml"
                    val chapterTitle = "Page $pageNum"

                    val paragraphs = rawText.split("\n")
                        .filter { it.isNotBlank() }
                        .joinToString("\n") { "  <p>${escapeXml(it.trim())}</p>" }

                    val xhtmlContent = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                            "<!DOCTYPE html>\n" +
                            "<html xmlns=\"http://www.w3.org/1999/xhtml\" xml:lang=\"$selectedLangCode\">\n" +
                            "<head>\n" +
                            "  <title>$escapedTitle - $chapterTitle</title>\n" +
                            "</head>\n" +
                            "<body>\n" +
                            "  <h2>$chapterTitle</h2>\n" +
                            "$paragraphs\n" +
                            "</body>\n" +
                            "</html>"

                    addZipTextEntry(zip, "OEBPS/$xhtmlName", xhtmlContent)

                    manifestBuilder.append("    <item id=\"page_$pageNum\" href=\"$xhtmlName\" media-type=\"application/xhtml+xml\"/>\n")
                    spineBuilder.append("    <itemref idref=\"page_$pageNum\"/>\n")

                    ncxNavMapBuilder.append(
                        "    <navPoint id=\"navPoint-$pageNum\" playOrder=\"$pageNum\">\n" +
                                "      <navLabel><text>$chapterTitle</text></navLabel>\n" +
                                "      <content src=\"$xhtmlName\"/>\n" +
                                "    </navPoint>\n"
                    )

                    navLiBuilder.append("      <li><a href=\"$xhtmlName\">$chapterTitle</a></li>\n")
                }

                val navXhtml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                        "<!DOCTYPE html>\n" +
                        "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"$selectedLangCode\">\n" +
                        "<head>\n" +
                        "  <title>목차</title>\n" +
                        "</head>\n" +
                        "<body>\n" +
                        "  <nav epub:type=\"toc\" id=\"toc\">\n" +
                        "    <h1>목차</h1>\n" +
                        "    <ol>\n" +
                        navLiBuilder.toString() +
                        "    </ol>\n" +
                        "  </nav>\n" +
                        "</body>\n" +
                        "</html>"
                addZipTextEntry(zip, "OEBPS/nav.xhtml", navXhtml)

                val ncxXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">\n" +
                        "  <head>\n" +
                        "    <meta name=\"dtb:uid\" content=\"$bookUuid\"/>\n" +
                        "    <meta name=\"dtb:depth\" content=\"1\"/>\n" +
                        "  </head>\n" +
                        "  <docTitle><text>$escapedTitle</text></docTitle>\n" +
                        "  <navMap>\n" +
                        ncxNavMapBuilder.toString() +
                        "  </navMap>\n" +
                        "</ncx>"
                addZipTextEntry(zip, "OEBPS/toc.ncx", ncxXml)

                val opfXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"BookId\" version=\"3.0\">\n" +
                        "  <metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n" +
                        "    <dc:title>$escapedTitle</dc:title>\n" +
                        "    <dc:language>$selectedLangCode</dc:language>\n" +
                        "    <dc:identifier id=\"BookId\">urn:uuid:$bookUuid</dc:identifier>\n" +
                        "    <meta property=\"dcterms:modified\">$modifiedDate</meta>\n" +
                        "  </metadata>\n" +
                        "  <manifest>\n" +
                        "    <item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>\n" +
                        "    <item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n" +
                        manifestBuilder.toString() +
                        "  </manifest>\n" +
                        "  <spine toc=\"ncx\">\n" +
                        spineBuilder.toString() +
                        "  </spine>\n" +
                        "</package>"
                addZipTextEntry(zip, "OEBPS/content.opf", opfXml)
            }
        }
    }

    private fun escapeXml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun addZipTextEntry(zip: ZipOutputStream, path: String, content: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun createDownloadOutputStream(fileName: String, mimeType: String): OutputStream? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        return uri?.let { contentResolver.openOutputStream(it) }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        recognizer.close()
    }
}