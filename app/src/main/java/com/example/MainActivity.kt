package com.example

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.assistant.GeminiVoiceService
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.GeminiBlue
import com.example.ui.theme.GeminiCyan
import com.example.ui.theme.GeminiGreen
import com.example.ui.theme.GeminiPurple
import com.example.ui.theme.GeminiRed
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_GALLERY = "extra_open_gallery"
        const val EXTRA_OPEN_MEDIA_NAME = "extra_open_media_name"
    }

    private var openGalleryRequest by mutableStateOf(false)
    private var openMediaNameRequest by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleLaunchIntent(intent)
        setContent {
            MyApplicationTheme {
                MainScreen(
                    openGalleryRequest = openGalleryRequest,
                    openMediaNameRequest = openMediaNameRequest,
                    onGalleryRequestConsumed = {
                        openGalleryRequest = false
                        openMediaNameRequest = null
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_GALLERY, false) == true) {
            openGalleryRequest = true
            openMediaNameRequest = intent.getStringExtra(EXTRA_OPEN_MEDIA_NAME)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    openGalleryRequest: Boolean = false,
    openMediaNameRequest: String? = null,
    onGalleryRequestConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val captureState by CaptureStateManager.state.collectAsState()

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
        )
    }
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }
    var includeAudio by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Kontroller, 1: Galeri, 2: Mimari, 3: APK İndir

    var recentCaptures by remember { mutableStateOf<List<CapturedMediaItem>>(emptyList()) }
    var viewerData by remember { mutableStateOf<Pair<CapturedMediaItem, List<CapturedMediaItem>>?>(null) }

    // MediaProjection Activity Result Launcher
    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            CaptureStateManager.setProjectionPermission(result.resultCode, result.data)
            ScreenCaptureService.startService(context, result.resultCode, result.data!!, includeAudio)
            Toast.makeText(context, "Ekran yakalama servisi başlatıldı!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Ekran yakalama izni verilmedi.", Toast.LENGTH_SHORT).show()
        }
    }

    // Overlay İzin İsteme Launcher
    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
        if (hasOverlayPermission && !captureState.isOverlayActive) {
            FloatingOverlayService.startService(context)
        }
    }

    // Bildirim İzni İsteme Launcher
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        hasNotificationPermission = isGranted
    }

    // Mikrofon İzni İsteme Launcher
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        hasAudioPermission = isGranted
        if (isGranted) includeAudio = true
    }

    // Galeri yenileme
    val refreshGallery: () -> Unit = {
        scope.launch {
            val loaded = CapturedMediaRepository.loadRecentCaptures(context)
            recentCaptures = loaded
        }
    }

    // Asistan ve izin durumlarını yaşam döngüsüne göre senkronize et
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                CaptureStateManager.loadPrefs(context)
                CaptureStateManager.updateAssistantActive(GeminiVoiceService.isAssistantDefault(context))
                refreshGallery()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(captureState.lastCapturedImageUri, captureState.lastCapturedVideoUri) {
        refreshGallery()
    }

    LaunchedEffect(Unit) {
        CaptureStateManager.loadPrefs(context)
        CaptureStateManager.updateAssistantActive(GeminiVoiceService.isAssistantDefault(context))
        refreshGallery()
    }

    LaunchedEffect(openGalleryRequest, openMediaNameRequest) {
        if (openGalleryRequest) {
            selectedTab = 1
            val loaded = CapturedMediaRepository.loadRecentCaptures(context)
            recentCaptures = loaded
            if (!openMediaNameRequest.isNullOrBlank()) {
                val target = loaded.firstOrNull { it.name == openMediaNameRequest }
                if (target != null) {
                    viewerData = target to loaded
                }
            }
            onGalleryRequestConsumed()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(GeminiBlue, GeminiPurple, GeminiCyan)
                                    )
                                )
                                .padding(2.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                                    .background(DarkSurface),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CameraAlt,
                                    contentDescription = "Logo",
                                    tint = GeminiCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Screen Overlay Recorder",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary
                            )
                            val (statusText, statusColor) = when {
                                captureState.isRecording ->
                                    "● Sessiz Kayıt (${captureState.recordingFrameCount} kare)" to GeminiRed
                                captureState.isEncodingVideo ->
                                    "⏳ MP4 Video Oluşturuluyor..." to GeminiCyan
                                captureState.isServiceRunning && captureState.isAssistantActive ->
                                    "● Asistan + Canlı Servis Aktif" to GeminiGreen
                                captureState.isAssistantActive ->
                                    "● Asistan Aktif (Sessiz Mod Hazır)" to GeminiGreen
                                captureState.isServiceRunning ->
                                    "● Canlı Servis Aktif" to GeminiGreen
                                else ->
                                    "○ Kurulum Bekliyor" to TextSecondary
                            }
                            Text(
                                text = statusText,
                                fontSize = 11.sp,
                                color = statusColor
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = DarkSurface
                )
            )
        },
        containerColor = DarkBackground
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Sekmeler
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = DarkSurface,
                contentColor = GeminiCyan
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Kontroller") }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = {
                        selectedTab = 1
                        refreshGallery()
                    },
                    text = { Text("Galeri (${recentCaptures.size})") }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text("Mimari") }
                )
                Tab(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    text = { Text("APK İndir 🚀") }
                )
            }

            when (selectedTab) {
                0 -> ControlPanelTab(
                    context = context,
                    recentCapturesCount = recentCaptures.size,
                    hasOverlayPermission = hasOverlayPermission,
                    hasNotificationPermission = hasNotificationPermission,
                    hasAudioPermission = hasAudioPermission,
                    includeAudio = includeAudio,
                    onToggleAudio = { enabled ->
                        if (enabled && !hasAudioPermission) {
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            includeAudio = enabled
                        }
                    },
                    onRequestOverlay = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        overlayPermissionLauncher.launch(intent)
                    },
                    onRequestMediaProjection = {
                        val mpManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
                    },
                    onRequestNotification = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onToggleFloatingOverlay = {
                        if (!hasOverlayPermission) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            overlayPermissionLauncher.launch(intent)
                        } else if (captureState.isOverlayActive) {
                            FloatingOverlayService.stopService(context)
                        } else {
                            FloatingOverlayService.startService(context)
                        }
                    },
                    onOpenGallery = {
                        selectedTab = 1
                        refreshGallery()
                    },
                    onStopService = {
                        ScreenCaptureService.stopService(context)
                        FloatingOverlayService.stopService(context)
                    }
                )
                1 -> InAppGalleryScreen(
                    items = recentCaptures,
                    onRefresh = refreshGallery,
                    onOpenViewer = { clickedItem, filteredList ->
                        viewerData = clickedItem to filteredList
                    },
                    onDeleteSingle = { item ->
                        scope.launch {
                            val deleted = CapturedMediaRepository.deleteItem(context, item)
                            if (deleted) {
                                refreshGallery()
                                Toast.makeText(context, "Medya silindi.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onDeleteBatch = { selectedItems ->
                        scope.launch {
                            var deletedCount = 0
                            for (item in selectedItems) {
                                if (CapturedMediaRepository.deleteItem(context, item)) {
                                    deletedCount++
                                }
                            }
                            refreshGallery()
                            Toast.makeText(context, "$deletedCount dosya silindi.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onShare = { item ->
                        shareMediaUri(context, item.uri, item.isVideo)
                    },
                    onExportSingle = { item ->
                        scope.launch {
                            val savedUri = withContext(Dispatchers.IO) {
                                val file = item.file
                                if (file != null && file.exists()) {
                                    FrameCaptureHelper.exportToPublicGallery(context, file)
                                } else null
                            }
                            Toast.makeText(
                                context,
                                if (savedUri != null) "✓ Telefon galerisine aktarıldı!" else "Galeriye aktarılamadı.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onExportBatch = { batchItems ->
                        scope.launch {
                            val count = CapturedMediaRepository.exportMultipleToPublicGallery(context, batchItems)
                            Toast.makeText(
                                context,
                                if (count > 0) "✓ $count dosya telefon galerisine aktarıldı!" else "Dosyalar aktarılamadı.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
                2 -> ArchitectureTab()
                3 -> ApkDownloadTab(context = context)
            }
        }
    }

    // Tam Ekran Uygulama İçi Galeri & Video Oynatıcı
    viewerData?.let { (initialItem, list) ->
        FullscreenGalleryViewer(
            items = list,
            initialItem = initialItem,
            onDismiss = { viewerData = null },
            onShare = { item -> shareMediaUri(context, item.uri, item.isVideo) },
            onExportToGallery = { item ->
                withContext(Dispatchers.IO) {
                    val file = item.file
                    file != null && file.exists() && FrameCaptureHelper.exportToPublicGallery(context, file) != null
                }
            },
            onDelete = { item ->
                scope.launch {
                    val deleted = CapturedMediaRepository.deleteItem(context, item)
                    if (deleted) {
                        val updated = CapturedMediaRepository.loadRecentCaptures(context)
                        recentCaptures = updated
                        val remainingList = list.filterNot { it.id == item.id }
                        if (remainingList.isEmpty()) {
                            viewerData = null
                        } else {
                            viewerData = remainingList.first() to remainingList
                        }
                        Toast.makeText(context, "Medya silindi.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
}

@Composable
fun ControlPanelTab(
    context: Context,
    recentCapturesCount: Int,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasAudioPermission: Boolean,
    includeAudio: Boolean,
    onToggleAudio: (Boolean) -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestMediaProjection: () -> Unit,
    onRequestNotification: () -> Unit,
    onToggleFloatingOverlay: () -> Unit,
    onOpenGallery: () -> Unit,
    onStopService: () -> Unit
) {
    val captureState by CaptureStateManager.state.collectAsState()
    val canCaptureNow = captureState.isAssistantActive || (captureState.isProjectionReady && captureState.isServiceRunning)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 1. Ana Asistan & Güç Tuşu Hero Kartı
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.5.dp, GeminiPurple),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(GeminiPurple.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CameraAlt,
                                    contentDescription = null,
                                    tint = GeminiCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Gemini Sessiz Asistan",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextPrimary
                                )
                                Text(
                                    text = "Ekran Paylaşımı Olmadan Ardışık Kare Video",
                                    fontSize = 11.sp,
                                    color = GeminiCyan
                                )
                            }
                        }

                        val (badgeText, badgeColor) = when {
                            captureState.isRecording -> "🔴 Kayıt Sürüyor" to GeminiRed
                            captureState.isEncodingVideo -> "⏳ MP4 İşleniyor" to GeminiCyan
                            captureState.isAssistantActive -> "● Asistan Aktif" to GeminiGreen
                            captureState.isServiceRunning -> "● Servis Hazır" to GeminiGreen
                            else -> "Kurulum Gerekli" to GeminiBlue
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(badgeColor.copy(alpha = 0.2f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = badgeText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = badgeColor
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "Ekran paylaşımı (MediaProjection) kullanmadığı için sohbet uygulamalarına bildirim göndermez. Güç tuşuna basılı tuttuğunuzda Asistan üzerinden arka arkaya kareler yakalar ve MP4 videoya çevirir.",
                        fontSize = 12.sp,
                        color = TextSecondary,
                        lineHeight = 16.sp
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = {
                            try {
                                val intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                try {
                                    context.startActivity(Intent("android.settings.MANAGE_DEFAULT_APPS_SETTINGS").apply {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    })
                                } catch (ignored: Exception) {
                                    Toast.makeText(context, "Lütfen Ayarlar > Uygulamalar > Varsayılan Asistan menüsünden seçin.", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (captureState.isAssistantActive) DarkSurfaceVariant else GeminiPurple,
                            contentColor = if (captureState.isAssistantActive) GeminiGreen else Color.White
                        ),
                        border = if (captureState.isAssistantActive) BorderStroke(1.dp, GeminiGreen) else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("set_default_assistant_button")
                    ) {
                        Icon(
                            imageVector = if (captureState.isAssistantActive) Icons.Default.CheckCircle else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (captureState.isAssistantActive) "✓ Varsayılan Asistan Aktif (Sıfır Bildirim)" else "1. Varsayılan Asistan Olarak Ata (Zorunlu)",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "İpucu: Asistan ayarlarında bu uygulamayı seçin ve 'Ekran görüntüsü kullan' seçeneğinin açık olduğundan emin olun.",
                        fontSize = 11.sp,
                        color = TextSecondary,
                        lineHeight = 15.sp
                    )
                }
            }
        }

        // 2. Basılı Tutunca (Güç Tuşu) Mod Seçimi & FPS Ayarları
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "⚡ Güç Tuşuna Basılı Tutunca Ne Olsun?",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    TriggerModeOptionCard(
                        selected = captureState.assistantTriggerMode == AssistantTriggerMode.BURST_VIDEO,
                        title = "🎥 Ardışık Kare Video (Başlat / Durdur)",
                        description = "Güç tuşuna 1 kez basılı tuttuğunuzda sessizce ardışık kareler almaya başlar; tekrar basılı tutunca durdurur ve MP4 videoya dönüştürür.",
                        accentColor = GeminiPurple,
                        testTag = "mode_burst_video",
                        onClick = { CaptureStateManager.setAssistantTriggerMode(context, AssistantTriggerMode.BURST_VIDEO) }
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    TriggerModeOptionCard(
                        selected = captureState.assistantTriggerMode == AssistantTriggerMode.SINGLE_SHOT,
                        title = "📸 Tek Fotoğraf (2x Hızlı Güç = Video)",
                        description = "1 kez basılı tutunca tek fotoğraf alır. Güç tuşuna hızlıca 2 kez basınca sessiz kare video kaydını başlatıp durdurur.",
                        accentColor = GeminiCyan,
                        testTag = "mode_single_shot",
                        onClick = { CaptureStateManager.setAssistantTriggerMode(context, AssistantTriggerMode.SINGLE_SHOT) }
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    val perfSnap by PerfTelemetry.snapshot.collectAsState()
                    val deviceSupports60At720 = remember {
                        SurfaceVideoEncoder.isRateSupported(720, 1600, 60)
                    }
                    val deviceSupports60At1080 = remember {
                        SurfaceVideoEncoder.isRateSupported(1080, 2400, 60)
                    }
                    val activeSupports60 = if (captureState.resolutionPreset == RecordingResolutionPreset.HD_720) {
                        deviceSupports60At720
                    } else {
                        deviceSupports60At1080
                    }

                    Text(
                        text = "Çözünürlük (Mod 2 • 16-Piksel Makroblok Hizalı)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        RecordingResolutionPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = captureState.resolutionPreset == preset,
                                onClick = { CaptureStateManager.setResolutionPreset(context, preset) },
                                label = { Text(preset.label, fontSize = 11.sp) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("res_chip_${preset.shortEdge}"),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = GeminiPurple.copy(alpha = 0.22f),
                                    selectedLabelColor = GeminiCyan,
                                    labelColor = TextSecondary
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Kare Hızı Hedefi: ${captureState.burstFps} FPS" +
                            if (captureState.burstFps >= 50 && !activeSupports60) " (Cihaz 30 FPS'ye düşürür)" else "",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))

                    val fpsOptions = listOf(
                        30 to "30 FPS (Varsayılan)",
                        60 to if (activeSupports60) "60 FPS (Donanım)" else "60 FPS (Otomatik)"
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        fpsOptions.forEach { (fps, label) ->
                            FilterChip(
                                selected = captureState.burstFps == fps,
                                onClick = { CaptureStateManager.setBurstFps(context, fps) },
                                label = { Text(label, fontSize = 11.sp) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("fps_chip_$fps"),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = GeminiCyan.copy(alpha = 0.2f),
                                    selectedLabelColor = GeminiCyan,
                                    labelColor = TextSecondary
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Mod 1 (Asistan) sistem kısıtı nedeniyle ~2-4 FPS tavanındadır. Gerçek 30/60 FPS sıfır-kopya kayıt için aşağıdaki Mod 2 (Canlı Ekran Servisi) kullanılır; hedef uygulamada onScreenCapture tetiklemez.",
                        fontSize = 10.sp,
                        color = TextSecondary,
                        lineHeight = 14.sp
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = Icons.Default.VisibilityOff,
                                contentDescription = null,
                                tint = if (captureState.hideOverlayDuringRecording) GeminiCyan else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(text = "Kayda Butonu Dahil Etme", color = TextPrimary, fontSize = 13.sp)
                                Text(
                                    text = "Kayıt başında yüzen bandı tek seferde gizler (titreme yok)",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = captureState.hideOverlayDuringRecording,
                            onCheckedChange = { CaptureStateManager.setHideOverlayDuringRecording(context, it) },
                            modifier = Modifier.testTag("hide_overlay_switch"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = GeminiCyan
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = Icons.Default.Vibration,
                                contentDescription = null,
                                tint = if (captureState.silentHapticOnly) GeminiGreen else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(text = "Kayıtta Ekranda Yazı Çıkmasın", color = TextPrimary, fontSize = 13.sp)
                                Text(
                                    text = if (captureState.silentHapticOnly) "Sadece gizli titreşimle başlat/bitir sinyali verir" else "Ekranda kısa durum mesajı gösterir",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = captureState.silentHapticOnly,
                            onCheckedChange = { CaptureStateManager.setSilentHapticOnly(context, it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = GeminiGreen
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = Icons.Default.Speed,
                                contentDescription = null,
                                tint = if (captureState.enablePerfTelemetry) GeminiPurple else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(text = "FPS Telemetri (ScreenCapturePerf)", color = TextPrimary, fontSize = 13.sp)
                                Text(
                                    text = "Saniyede 1 kez Logcat + mini geliştirici göstergesi",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = captureState.enablePerfTelemetry,
                            onCheckedChange = { CaptureStateManager.setEnablePerfTelemetry(context, it) },
                            modifier = Modifier.testTag("perf_telemetry_switch"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = GeminiPurple
                            )
                        )
                    }

                    if (captureState.enablePerfTelemetry) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            color = DarkSurfaceVariant,
                            border = BorderStroke(1.dp, GeminiPurple.copy(alpha = 0.5f)),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Backend: %s • %s • %d kbps",
                                        perfSnap.activeBackend,
                                        perfSnap.resolution,
                                        perfSnap.bitrateKbps
                                    ),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = GeminiCyan
                                )
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Capture: %.1f FPS • Encoded: %.1f FPS • Drop: %d • Avg: %.0fms (Max: %.0fms)",
                                        perfSnap.captureFps,
                                        perfSnap.encodedFps,
                                        perfSnap.droppedFrames,
                                        perfSnap.avgFrameIntervalMs,
                                        perfSnap.maxFrameIntervalMs
                                    ),
                                    fontSize = 10.sp,
                                    color = TextPrimary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedButton(
                        onClick = {
                            try {
                                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            } catch (_: Exception) {
                                Toast.makeText(
                                    context,
                                    "Ayarlar > Uygulamalar > Pil Tasarrufu > Kısıtlama yok seçeneğini açın.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        border = BorderStroke(1.dp, GeminiGreen.copy(alpha = 0.7f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("battery_optimization_button")
                    ) {
                        Icon(Icons.Default.BatterySaver, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "HyperOS/MIUI Pil Optimizasyonu ('Kısıtlama yok')",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // 3. Hızlı Eylemler ve Yüzen Bant Kontrolü
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Hızlı Eylemler & Galeri",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = { CaptureStateManager.triggerScreenshot() },
                        enabled = canCaptureNow,
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiBlue),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("instant_screenshot_button")
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Sessiz Ekran Görüntüsü Al")
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Button(
                        onClick = { CaptureStateManager.triggerToggleRecording() },
                        enabled = (canCaptureNow || captureState.isRecording) && !captureState.isEncodingVideo,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (captureState.isRecording) GeminiRed else GeminiPurple
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("toggle_recording_button")
                    ) {
                        Icon(
                            imageVector = if (captureState.isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            when {
                                captureState.isEncodingVideo -> "MP4 Video Hazırlanıyor..."
                                captureState.isRecording -> {
                                    val min = captureState.recordingDurationSec / 60
                                    val sec = captureState.recordingDurationSec % 60
                                    String.format(Locale.US, "Kaydı Durdur (%02d:%02d • %d kare)", min, sec, captureState.recordingFrameCount)
                                }
                                else -> "Sessiz Kare Video Kaydını Başlat"
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onToggleFloatingOverlay,
                            border = BorderStroke(1.dp, if (captureState.isOverlayActive) GeminiRed else GeminiCyan),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = if (captureState.isOverlayActive) GeminiRed else GeminiCyan
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("toggle_overlay_button")
                        ) {
                            Icon(Icons.Default.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = when {
                                    !hasOverlayPermission -> "Yüzen Bant İzni"
                                    captureState.isOverlayActive -> "Bandı Kapat"
                                    else -> "Yüzen Bant Aç"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenGallery,
                            border = BorderStroke(1.dp, GeminiGreen),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiGreen),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("open_inapp_gallery_button")
                        ) {
                            Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Galeriyi Aç ($recentCapturesCount)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // 4. Opsiyonel / Gelişmiş Ekran Paylaşımı Modu
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Mod 2: Sıfır Kopya Video (30/60 FPS • MediaProjection)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = GeminiCyan
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Android 14+ uyumlu tekil VirtualDisplay doğrudan donanımsal MediaCodec Surface hattına bağlanır (CPU kopyası ve GC sıfır). Hedef uygulamanın onScreenCapture geri çağrısını tetiklemez; yalnızca Android'in sistem ekran paylaşımı göstergesini açar.",
                        fontSize = 11.sp,
                        color = TextSecondary,
                        lineHeight = 15.sp
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = null,
                                tint = if (includeAudio) GeminiCyan else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(text = "Mikrofon Sesi (İzole AAC Thread)", color = TextPrimary, fontSize = 13.sp)
                                Text(
                                    text = if (includeAudio) "Video ile monotonik saatte senkronize edilir" else "Sessiz kayıt",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = includeAudio,
                            onCheckedChange = onToggleAudio,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = GeminiCyan
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = Icons.Default.PhotoLibrary,
                                contentDescription = null,
                                tint = if (captureState.autoExportToGallery) GeminiGreen else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(text = "Otomatik Galeriye Aktar", color = TextPrimary, fontSize = 13.sp)
                                Text(
                                    text = if (captureState.autoExportToGallery) "Pictures/ScreenCaptures & Movies/ScreenRecordings" else "Gizli sandbox (filesDir/captures) — önerilir",
                                    fontSize = 10.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = captureState.autoExportToGallery,
                            onCheckedChange = { CaptureStateManager.setAutoExportToGallery(context, it) },
                            modifier = Modifier.testTag("auto_export_switch"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = GeminiGreen
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedButton(
                        onClick = onRequestMediaProjection,
                        border = BorderStroke(1.dp, if (captureState.isProjectionReady) GeminiGreen else GeminiCyan),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (captureState.isProjectionReady) GeminiGreen else GeminiCyan
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("projection_permission_button")
                    ) {
                        Icon(
                            imageVector = if (captureState.isProjectionReady) Icons.Default.CheckCircle else Icons.AutoMirrored.Filled.ScreenShare,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (captureState.isProjectionReady) "✓ Mod 2 Canlı Servis Aktif (30/60 FPS)" else "Mod 2 Canlı Ekran Servisini Başlat",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    if (captureState.isServiceRunning || captureState.isOverlayActive) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onStopService,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiRed),
                            border = BorderStroke(1.dp, GeminiRed),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Canlı Servisi ve Bandı Durdur", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TriggerModeOptionCard(
    selected: Boolean,
    title: String,
    description: String,
    accentColor: Color,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = if (selected) accentColor.copy(alpha = 0.14f) else DarkSurfaceVariant,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) accentColor else DarkBorder
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = accentColor,
                    unselectedColor = TextSecondary
                )
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    color = TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

@Composable
fun ActionRuleItem(
    badge: String,
    badgeColor: Color,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkSurfaceVariant)
            .padding(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(badgeColor.copy(alpha = 0.2f))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text(
                text = badge,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = badgeColor
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                lineHeight = 15.sp
            )
        }
    }
}

@Composable
fun PermissionItem(
    icon: ImageVector,
    title: String,
    description: String,
    isGranted: Boolean,
    onRequest: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkSurfaceVariant)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isGranted) GeminiGreen else TextSecondary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }

        if (isGranted) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = "Verildi",
                tint = GeminiGreen,
                modifier = Modifier.size(24.dp)
            )
        } else {
            Button(
                onClick = onRequest,
                colors = ButtonDefaults.buttonColors(containerColor = GeminiCyan),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag(testTag)
            ) {
                Text(
                    text = "İzin Ver",
                    color = Color.Black,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
fun ArchitectureTab() {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Sessiz Asistan & Bellek Mimarisi",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GeminiCyan
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Bu uygulama klasik ekran görüntüsü/kayıt bildirim API'lerini veya kamuya açık MediaStore dizinlerini otomatik tetiklemez:",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        }

        item {
            ArchStepItem(
                step = "1",
                title = "Mod 1 — Sıfır Sistem Göstergeli Asistan (VoiceInteractionSession)",
                desc = "MediaProjection kullanmadan tekil kare alır (~2-4 FPS OS tavanı). Hiçbir ekran paylaşımı göstergesi açmaz."
            )
        }

        item {
            ArchStepItem(
                step = "2",
                title = "Mod 2 — Sıfır Kopya Surface Video (30/60 FPS, Android 14+ Tekil VirtualDisplay)",
                desc = "MediaProjection + tekil VirtualDisplay doğrudan MediaCodec.createInputSurface() hattına bağlanır. CPU kopyası ve GC sıfırdır; onScreenCapture geri çağrısını tetiklemez."
            )
        }

        item {
            ArchStepItem(
                step = "3",
                title = "İzole Ses Hattı (AudioRecord → AAC) ve Monotonik PTS Senkronizasyonu",
                desc = "Mikrofon sesi ayrı thread üzerinde kodlanır; video ve ses System.nanoTime()/1000L saatiyle senkronize edilir ve 0-kare çökme koruması uygulanır."
            )
        }

        item {
            ArchStepItem(
                step = "4",
                title = "İzole Sandbox + Opsiyonel MediaStore (IS_PENDING)",
                desc = "Tüm kayıtlar varsayılan olarak filesDir/captures içinde tutulur. Dışa aktarım yalnızca Dispatchers.IO üzerinde Pictures/ScreenCaptures ve Movies/ScreenRecordings klasörlerine yapılır."
            )
        }
    }
}

@Composable
fun ArchStepItem(step: String, title: String, desc: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkSurface)
            .border(1.dp, DarkBorder, RoundedCornerShape(12.dp))
            .padding(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(GeminiPurple),
            contentAlignment = Alignment.Center
        ) {
            Text(text = step, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(text = title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = desc, color = TextSecondary, fontSize = 12.sp)
        }
    }
}

private fun shareMediaUri(context: Context, uri: Uri, isVideo: Boolean) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = if (isVideo) "video/mp4" else "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(shareIntent, "Medya Paylaş"))
}

@Composable
fun ApkDownloadTab(context: Context) {
    val prefs = remember { context.getSharedPreferences("app_settings", Context.MODE_PRIVATE) }
    var githubRepo by remember { mutableStateOf(prefs.getString("github_repo", "") ?: "") }
    val clipboardManager = remember { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }

    val cleanRepo = githubRepo.trim()
        .removePrefix("https://github.com/")
        .removePrefix("http://github.com/")
        .removeSuffix(".git")
        .trim('/')

    val hasRepo = cleanRepo.isNotBlank() && cleanRepo.contains("/")
    val rawRepoApkUrl = if (hasRepo) "https://github.com/$cleanRepo/raw/main/ScreenCaptureOverlay.apk" else "https://github.com"
    val releasesUrl = if (hasRepo) "https://github.com/$cleanRepo/releases" else "https://github.com"
    val directApkUrl = if (hasRepo) "https://github.com/$cleanRepo/releases/latest/download/ScreenCaptureOverlay-release.apk" else "https://github.com"
    val actionsUrl = if (hasRepo) "https://github.com/$cleanRepo/actions" else "https://github.com"

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "GitHub Otomatik APK İndirme",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GeminiCyan
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Deponuzda hazır yapılandırılmış GitHub Actions CI/CD (.github/workflows/build-apk.yml) bulunmaktadır. Kodu GitHub'a push ettiğinizde otomatik olarak APK derlenip Releases kısmına yüklenir.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "GitHub Deponuz (kullanici/repo-adi):",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))

                    OutlinedTextField(
                        value = githubRepo,
                        onValueChange = {
                            githubRepo = it
                            prefs.edit().putString("github_repo", it).apply()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("ornek: kullanici-adiniz/depo-adiniz", color = TextSecondary) },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = GeminiCyan,
                            unfocusedBorderColor = DarkBorder,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary
                        ),
                        singleLine = true
                    )

                    if (!hasRepo && githubRepo.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Lütfen 'kullanici/depo-adi' formatında giriniz.",
                            color = GeminiRed,
                            fontSize = 11.sp
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // 0. Prebuilt Raw APK from Repo (Immediate)
                    Button(
                        onClick = {
                            if (hasRepo) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawRepoApkUrl))
                                context.startActivity(intent)
                            } else {
                                Toast.makeText(context, "Lütfen önce yukarıya GitHub deponuzu girin.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiGreen),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⚡ Hazır APK'yı İndir (Doğrudan Repodan)", color = Color.White, fontWeight = FontWeight.Bold)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 1. Direct Release Link
                    Button(
                        onClick = {
                            if (hasRepo) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(releasesUrl))
                                context.startActivity(intent)
                            } else {
                                Toast.makeText(context, "Lütfen önce yukarıya GitHub deponuzu girin.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiCyan),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("🚀 Releases Sayfasına Git", color = Color.Black, fontWeight = FontWeight.Bold)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 2. Direct APK Download link
                    OutlinedButton(
                        onClick = {
                            if (hasRepo) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(directApkUrl))
                                context.startActivity(intent)
                            } else {
                                Toast.makeText(context, "Lütfen önce yukarıya GitHub deponuzu girin.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiCyan),
                        border = androidx.compose.foundation.BorderStroke(1.dp, GeminiCyan),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⚡ Doğrudan APK Dosyasını İndir (.apk)")
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 3. Actions Live Workflow Link
                    Button(
                        onClick = {
                            if (hasRepo) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(actionsUrl))
                                context.startActivity(intent)
                            } else {
                                Toast.makeText(context, "Lütfen önce yukarıya GitHub deponuzu girin.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiPurple),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⚙️ GitHub Actions Derleme Takibi", color = Color.White)
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "GitHub'a Yükleme ve Kurulum Adımları",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    StepCard(
                        number = "1",
                        title = "Projeyi GitHub'a Gönderin",
                        content = "git add .\ngit commit -m \"Add Screen Capture Overlay with CI/CD\"\ngit push origin main"
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    StepCard(
                        number = "2",
                        title = "GitHub Actions Otomatik Başlar",
                        content = "Deponuzdaki .github/workflows/build-apk.yml dosyası otomatik olarak tetiklenir ve bulutta Android ortamında APK'yı derler."
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    StepCard(
                        number = "3",
                        title = "APK'yı İndirin ve Yükleyin",
                        content = "GitHub deponuzun 'Releases' sekmesine gidin veya yukarıdaki 'En Son APK'yı İndir' butonuna basın. ScreenCaptureOverlay-debug.apk dosyasını indirip telefonunuza kurun!"
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    OutlinedButton(
                        onClick = {
                            val clip = ClipData.newPlainText("Git Commands", "git add .\ngit commit -m \"Add Screen Capture Overlay with CI/CD\"\ngit push origin main")
                            clipboardManager.setPrimaryClip(clip)
                            Toast.makeText(context, "Git komutları panoya kopyalandı!", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
                        border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("📋 Git Komutlarını Panoya Kopyala")
                    }
                }
            }
        }

        // 3. 404 Çözüm Kartı
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = androidx.compose.foundation.BorderStroke(1.dp, GeminiRed.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "🚨 404 Hatası veya Workflow Çalışmıyorsa Çözümü:",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = GeminiRed
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "GitHub Releases sayfası henüz en az 1 kez APK derlenip yayımlanmadığında '404 Not Found' verir. Çözmek için:",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "1. GitHub'da deponuzun 'Actions' sekmesine gidin. Eğer yeşil bir buton ('I understand my workflows...') çıkarsa tıklayıp onaylayın.\n\n" +
                               "2. Depo Ayarlarından: Settings > Actions > General > Workflow permissions bölümüne gidin ve 'Read and write permissions' seçip Save yapın.\n\n" +
                               "3. Actions sekmesinden sol menüdeki 'Build & Release Android APK' iş akışını seçip sağdaki 'Run workflow' butonuna basarak derlemeyi hemen başlatın!",
                        fontSize = 12.sp,
                        color = TextPrimary
                    )
                }
            }
        }
    }
}

@Composable
fun StepCard(number: String, title: String, content: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkSurfaceVariant)
            .padding(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(GeminiBlue),
            contentAlignment = Alignment.Center
        ) {
            Text(text = number, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(text = title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = content, color = TextSecondary, fontSize = 12.sp)
        }
    }
}
