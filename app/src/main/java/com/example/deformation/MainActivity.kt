package com.example.deformation

import android.content.ContentValues
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commonmark.parser.Parser
import org.commonmark.renderer.text.TextContentRenderer
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Calendar

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // PdfBox 리소스 초기화
        PDFBoxResourceLoader.init(applicationContext)

        setContent {
            DeformationApp()
        }
    }
}

// =========================================================================
// 1. 데이터 모델 및 테마 열거형
// =========================================================================
enum class ThemeMode(val label: String) {
    MANUAL_LIGHT("밝은 테마"),
    MANUAL_DARK("어두운 테마"),
    AUTO_TIME("시간 자동 전환 (야간 19:00~07:00)"),
    AUTO_LIGHT_SENSOR("조도 센서 자동 전환 (주변 밝기 감지)")
}

data class DocFileItem(
    val id: String,
    val name: String,
    val format: String, // "TXT", "MD", "PDF"
    val uri: Uri
)

data class ProjectItem(
    val id: String,
    val name: String,
    val files: List<DocFileItem> = emptyList()
)

data class ConvertedResult(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray
)

// =========================================================================
// 2. 하드웨어 조도 센서(TYPE_LIGHT) 및 시간 기반 스마트 테마 감지기
// =========================================================================
@Composable
fun rememberSmartDarkTheme(
    context: Context,
    themeMode: ThemeMode,
    luxThreshold: Float = 40f
): Boolean {
    var isDarkBySensor by remember { mutableStateOf(false) }

    DisposableEffect(themeMode) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val lux = event?.values?.get(0) ?: return
                if (lux < luxThreshold) {
                    isDarkBySensor = true
                } else if (lux > luxThreshold + 20f) {
                    isDarkBySensor = false
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        if (themeMode == ThemeMode.AUTO_LIGHT_SENSOR && lightSensor != null) {
            sensorManager.registerListener(listener, lightSensor, SensorManager.SENSOR_DELAY_UI)
        }

        onDispose {
            sensorManager.unregisterListener(listener)
        }
    }

    val isDarkByTime = remember(themeMode) {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        hour >= 19 || hour < 7
    }

    return when (themeMode) {
        ThemeMode.MANUAL_LIGHT -> false
        ThemeMode.MANUAL_DARK -> true
        ThemeMode.AUTO_TIME -> isDarkByTime
        ThemeMode.AUTO_LIGHT_SENSOR -> isDarkBySensor
    }
}

// =========================================================================
// 3. 메인 앱 UI (와이어프레임 1 -> 2 -> 3 -> 4 전체 흐름)
// =========================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeformationApp() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var currentThemeMode by remember { mutableStateOf(ThemeMode.MANUAL_DARK) }
    var showThemeSettingsDialog by remember { mutableStateOf(false) }
    val isDarkTheme = rememberSmartDarkTheme(context, currentThemeMode)

    // 샘플 없는 빈 프로젝트 리스트로 시작
    var projects by remember { mutableStateOf<List<ProjectItem>>(emptyList()) }
    var selectedProjectId by remember { mutableStateOf<String?>(null) }
    val selectedProject = projects.find { it.id == selectedProjectId }

    var showCreateProjectDialog by remember { mutableStateOf(false) }
    var isConverting by remember { mutableStateOf(false) }
    var pendingSaveResults by remember { mutableStateOf<List<ConvertedResult>?>(null) }

    val colorScheme = if (isDarkTheme) darkColorScheme() else lightColorScheme()

    MaterialTheme(colorScheme = colorScheme) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Text(
                                text = selectedProject?.name ?: "deformation",
                                fontWeight = FontWeight.Bold
                            )
                        },
                        navigationIcon = {
                            if (selectedProject != null) {
                                IconButton(onClick = { selectedProjectId = null }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로가기")
                                }
                            }
                        },
                        actions = {
                            IconButton(onClick = { showThemeSettingsDialog = true }) {
                                Icon(Icons.Default.Settings, contentDescription = "테마 설정")
                            }
                        }
                    )
                }
            ) { innerPadding ->
                Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
                    if (selectedProject == null) {
                        // [화면 1] 프로젝트 목록
                        ProjectListScreen(
                            projects = projects,
                            onSelectProject = { selectedProjectId = it.id },
                            onDeleteProject = { target ->
                                projects = projects.filterNot { it.id == target.id }
                            },
                            onAddProjectClick = { showCreateProjectDialog = true }
                        )
                    } else {
                        // [화면 2 & 3] 파일 추가 및 변환 창
                        ProjectWorkspaceScreen(
                            project = selectedProject,
                            isConverting = isConverting,
                            onAddFiles = { newFiles ->
                                projects = projects.map {
                                    if (it.id == selectedProject.id) it.copy(files = it.files + newFiles)
                                    else it
                                }
                            },
                            onRemoveFile = { fileId ->
                                projects = projects.map {
                                    if (it.id == selectedProject.id) {
                                        it.copy(files = it.files.filterNot { f -> f.id == fileId })
                                    } else it
                                }
                            },
                            onConvertClick = { targetFormat ->
                                coroutineScope.launch {
                                    isConverting = true
                                    val results = DocumentConverterEngine.convertProjectFiles(
                                        context = context,
                                        files = selectedProject.files,
                                        targetFormat = targetFormat
                                    )
                                    isConverting = false
                                    if (results.isNotEmpty()) {
                                        pendingSaveResults = results
                                    } else {
                                        Toast.makeText(context, "변환할 수 있는 텍스트가 없습니다.", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                    }
                }
            }

            // 설정 팝업
            if (showThemeSettingsDialog) {
                ThemeSettingsDialog(
                    currentMode = currentThemeMode,
                    onModeSelected = { currentThemeMode = it },
                    onDismiss = { showThemeSettingsDialog = false }
                )
            }

            // 새 프로젝트 생성 팝업
            if (showCreateProjectDialog) {
                CreateProjectDialog(
                    onConfirm = { newName ->
                        val newProject = ProjectItem(
                            id = System.currentTimeMillis().toString(),
                            name = newName.ifBlank { "프로젝트 ${projects.size + 1}" }
                        )
                        projects = projects + newProject
                        showCreateProjectDialog = false
                        selectedProjectId = newProject.id
                    },
                    onDismiss = { showCreateProjectDialog = false }
                )
            }

            // [화면 4] 변환 완료 저장 팝업
            pendingSaveResults?.let { results ->
                AlertDialog(
                    onDismissRequest = { pendingSaveResults = null },
                    title = { Text("변환 완료", fontWeight = FontWeight.Bold) },
                    text = {
                        Text("총 ${results.size}개의 파일 변환이 완료되었습니다.\nDocuments/Deformation 폴더에 저장하시겠습니까?")
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingSaveResults = null }) {
                            Text("취소")
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            coroutineScope.launch {
                                var successCount = 0
                                results.forEach { item ->
                                    val saved = DocumentStorageHelper.saveToDocuments(
                                        context = context,
                                        fileName = item.fileName,
                                        mimeType = item.mimeType,
                                        bytes = item.bytes
                                    )
                                    if (saved) successCount++
                                }
                                pendingSaveResults = null
                                Toast.makeText(
                                    context,
                                    "Documents/Deformation 폴더에 ${successCount}개 저장 완료!",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }) {
                            Text("저장")
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun ProjectListScreen(
    projects: List<ProjectItem>,
    onSelectProject: (ProjectItem) -> Unit,
    onDeleteProject: (ProjectItem) -> Unit,
    onAddProjectClick: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (projects.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 64.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "생성된 프로젝트가 없습니다.\n아래 버튼을 눌러 프로젝트를 추가하세요.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(projects, key = { it.id }) { project ->
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (project.files.isEmpty()) "추가된 파일 없음"
                        else project.files.joinToString(", ") { it.name },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { onDeleteProject(project) }) {
                            Text("삭제")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = { onSelectProject(project) }) {
                            Text("확인")
                        }
                    }
                }
            }
        }

        item {
            OutlinedButton(
                onClick = onAddProjectClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text("프로젝트 추가하기", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
fun ProjectWorkspaceScreen(
    project: ProjectItem,
    isConverting: Boolean,
    onAddFiles: (List<DocFileItem>) -> Unit,
    onRemoveFile: (String) -> Unit,
    onConvertClick: (String) -> Unit
) {
    val context = LocalContext.current
    var selectedFormat by remember { mutableStateOf("PDF") }
    var formatDropdownExpanded by remember { mutableStateOf(false) }
    val supportedFormats = listOf("TXT", "MD", "PDF")

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val addedItems = uris.mapIndexed { index, uri ->
            val fileName = resolveFileName(context, uri) ?: "문서_${index + 1}.txt"
            val ext = fileName.substringAfterLast('.', "TXT").uppercase()
            DocFileItem(
                id = "${System.currentTimeMillis()}_$index",
                name = fileName,
                format = ext,
                uri = uri
            )
        }
        if (addedItems.isNotEmpty()) {
            onAddFiles(addedItems)
        }
    }

    if (project.files.isEmpty()) {
        // [화면 2] 파일추가 창
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            OutlinedButton(
                onClick = {
                    filePickerLauncher.launch(arrayOf("text/plain", "text/markdown", "application/pdf", "*/*"))
                },
                modifier = Modifier
                    .width(200.dp)
                    .height(56.dp),
                shape = RoundedCornerShape(28.dp)
            ) {
                Text("파일추가", style = MaterialTheme.typography.titleMedium)
            }
        }
    } else {
        // [화면 3] 변환 창
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(project.files, key = { it.id }) { file ->
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "파일형식: ${file.format}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Button(onClick = { onRemoveFile(file.id) }) {
                                    Text("삭제")
                                }
                            }
                        }
                    }
                }

                item {
                    OutlinedButton(
                        onClick = {
                            filePickerLauncher.launch(arrayOf("text/plain", "text/markdown", "application/pdf", "*/*"))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("파일추가", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box {
                    OutlinedButton(
                        onClick = { formatDropdownExpanded = true },
                        modifier = Modifier
                            .fillMaxWidth(0.75f)
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("변환형식: $selectedFormat")
                            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                        }
                    }

                    DropdownMenu(
                        expanded = formatDropdownExpanded,
                        onDismissRequest = { formatDropdownExpanded = false }
                    ) {
                        supportedFormats.forEach { format ->
                            DropdownMenuItem(
                                text = { Text("$format 로 변환") },
                                onClick = {
                                    selectedFormat = format
                                    formatDropdownExpanded = false
                                }
                            )
                        }
                    }
                }

                Button(
                    onClick = { onConvertClick(selectedFormat) },
                    enabled = !isConverting,
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .height(54.dp),
                    shape = RoundedCornerShape(27.dp)
                ) {
                    if (isConverting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Text("변환", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun ThemeSettingsDialog(
    currentMode: ThemeMode,
    onModeSelected: (ThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("화면 테마 설정", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "밝은/어두운 테마 또는 시간·조도 센서 자동 전환을 선택하세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                ThemeMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = (currentMode == mode),
                            onClick = { onModeSelected(mode) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = mode.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("확인") }
        }
    )
}

@Composable
fun CreateProjectDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("새 프로젝트 만들기") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("프로젝트 이름") },
                singleLine = true
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        },
        confirmButton = {
            Button(onClick = { onConfirm(text) }) { Text("만들기") }
        }
    )
}

fun resolveFileName(context: Context, uri: Uri): String? {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (cursor.moveToFirst() && nameIndex >= 0) {
            return cursor.getString(nameIndex)
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
}

// =========================================================================
// 4. 온디바이스 문서 변환 엔진 (TXT <-> MD <-> PDF)
// =========================================================================
object DocumentConverterEngine {

    suspend fun convertProjectFiles(
        context: Context,
        files: List<DocFileItem>,
        targetFormat: String
    ): List<ConvertedResult> = withContext(Dispatchers.IO) {
        val outputList = mutableListOf<ConvertedResult>()

        for (file in files) {
            try {
                // 1단계: 원본 파일(TXT, MD, PDF)에서 텍스트 추출
                val rawText = extractTextFromUri(context, file)
                if (rawText.isBlank()) continue

                val baseName = file.name.substringBeforeLast('.')
                val timestamp = System.currentTimeMillis() % 10000

                // 2단계: 목표 포맷(TXT, MD, PDF)으로 변환
                when (targetFormat.uppercase()) {
                    "TXT" -> {
                        val plainText = if (file.format == "MD") stripMarkdown(rawText) else rawText
                        outputList.add(
                            ConvertedResult(
                                fileName = "${baseName}_$timestamp.txt",
                                mimeType = "text/plain",
                                bytes = plainText.toByteArray(Charsets.UTF_8)
                            )
                        )
                    }
                    "MD" -> {
                        val markdownText = if (file.format == "MD") rawText else formatAsMarkdown(baseName, rawText)
                        outputList.add(
                            ConvertedResult(
                                fileName = "${baseName}_$timestamp.md",
                                mimeType = "text/markdown",
                                bytes = markdownText.toByteArray(Charsets.UTF_8)
                            )
                        )
                    }
                    "PDF" -> {
                        val cleanText = if (file.format == "MD") stripMarkdown(rawText) else rawText
                        val pdfBytes = createPdfBytes(cleanText)
                        outputList.add(
                            ConvertedResult(
                                fileName = "${baseName}_$timestamp.pdf",
                                mimeType = "application/pdf",
                                bytes = pdfBytes
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        outputList
    }

    private fun extractTextFromUri(context: Context, file: DocFileItem): String {
        return if (file.format.equals("PDF", ignoreCase = true)) {
            context.contentResolver.openInputStream(file.uri)?.use { inputStream ->
                PDDocument.load(inputStream).use { document ->
                    val stripper = PDFTextStripper()
                    stripper.getText(document)
                }
            } ?: ""
        } else {
            context.contentResolver.openInputStream(file.uri)?.bufferedReader(Charsets.UTF_8)?.use {
                it.readText()
            } ?: ""
        }
    }

    private fun stripMarkdown(markdown: String): String {
        val parser = Parser.builder().build()
        val document = parser.parse(markdown)
        val renderer = TextContentRenderer.builder().build()
        return renderer.render(document)
    }

    private fun formatAsMarkdown(title: String, text: String): String {
        val normalized = text.lines()
            .joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
        return "# $title\n\n$normalized"
    }

    private fun createPdfBytes(text: String): ByteArray {
        val pdfDocument = PdfDocument()
        val pageWidth = 595   // A4 가로 (pt)
        val pageHeight = 842  // A4 세로 (pt)
        val margin = 48f
        val contentWidth = (pageWidth - margin * 2).toInt()

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }

        val fullLayout = StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, contentWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(4f, 1.15f)
            .build()

        val maxPageContentHeight = pageHeight - margin * 2
        var currentLine = 0
        var pageNumber = 1

        while (currentLine < fullLayout.lineCount) {
            val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
            val page = pdfDocument.startPage(pageInfo)
            val canvas = page.canvas

            val startTop = fullLayout.getLineTop(currentLine)
            var endLine = currentLine

            while (endLine < fullLayout.lineCount) {
                val lineBottom = fullLayout.getLineBottom(endLine)
                if (lineBottom - startTop > maxPageContentHeight && endLine > currentLine) {
                    break
                }
                endLine++
            }

            canvas.save()
            canvas.translate(margin, margin - startTop)
            canvas.clipRect(0f, startTop.toFloat(), contentWidth.toFloat(), fullLayout.getLineBottom(endLine - 1).toFloat())
            fullLayout.draw(canvas)
            canvas.restore()

            pdfDocument.finishPage(page)
            currentLine = endLine
            pageNumber++
        }

        val outputStream = java.io.ByteArrayOutputStream()
        pdfDocument.writeTo(outputStream)
        pdfDocument.close()
        return outputStream.toByteArray()
    }
}

// =========================================================================
// 5. 기기 공용 Documents/Deformation 저장 헬퍼 (Scoped Storage)
// =========================================================================
object DocumentStorageHelper {

    private const val APP_FOLDER_NAME = "Deformation"

    suspend fun saveToDocuments(
        context: Context,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/$APP_FOLDER_NAME")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val resolver = context.contentResolver
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val itemUri = resolver.insert(collection, contentValues) ?: return@withContext false

                resolver.openOutputStream(itemUri)?.use { out: OutputStream ->
                    out.write(bytes)
                } ?: return@withContext false

                contentValues.clear()
                contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, contentValues, null, null)
                true
            } else {
                val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                val appDir = File(docsDir, APP_FOLDER_NAME).apply { if (!exists()) mkdirs() }
                FileOutputStream(File(appDir, fileName)).use { it.write(bytes) }
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
