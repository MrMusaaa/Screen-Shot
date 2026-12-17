package com.example

import android.content.Intent
import android.media.MediaPlayer
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.GeminiBlue
import com.example.ui.theme.GeminiCyan
import com.example.ui.theme.GeminiGreen
import com.example.ui.theme.GeminiPurple
import com.example.ui.theme.GeminiRed
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class GalleryFilter {
    ALL, PHOTOS, VIDEOS
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InAppGalleryScreen(
    items: List<CapturedMediaItem>,
    onRefresh: () -> Unit,
    onOpenViewer: (CapturedMediaItem, List<CapturedMediaItem>) -> Unit,
    onDeleteSingle: (CapturedMediaItem) -> Unit,
    onDeleteBatch: (List<CapturedMediaItem>) -> Unit,
    onShare: (CapturedMediaItem) -> Unit,
    onExportSingle: (CapturedMediaItem) -> Unit,
    onExportBatch: (List<CapturedMediaItem>) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var activeFilter by remember { mutableStateOf(GalleryFilter.ALL) }
    var isSelectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var longPressedItem by remember { mutableStateOf<CapturedMediaItem?>(null) }

    val photoCount = remember(items) { items.count { !it.isVideo } }
    val videoCount = remember(items) { items.count { it.isVideo } }

    val filteredItems = remember(items, activeFilter) {
        when (activeFilter) {
            GalleryFilter.ALL -> items
            GalleryFilter.PHOTOS -> items.filter { !it.isVideo }
            GalleryFilter.VIDEOS -> items.filter { it.isVideo }
        }
    }

    LaunchedEffect(items) {
        val validIds = items.map { it.id }.toSet()
        selectedIds = selectedIds.intersect(validIds)
        if (selectedIds.isEmpty() && items.isEmpty()) {
            isSelectionMode = false
        }
    }

    BackHandler(enabled = isSelectionMode) {
        isSelectionMode = false
        selectedIds = emptySet()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Filtre Sekmeleri (Tümü / Fotoğraflar / Videolar)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = activeFilter == GalleryFilter.ALL,
                onClick = { activeFilter = GalleryFilter.ALL },
                label = { Text("Tümü (${items.size})", fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = GeminiCyan.copy(alpha = 0.2f),
                    selectedLabelColor = GeminiCyan,
                    labelColor = TextSecondary
                ),
                modifier = Modifier.testTag("filter_all_chip")
            )
            FilterChip(
                selected = activeFilter == GalleryFilter.PHOTOS,
                onClick = { activeFilter = GalleryFilter.PHOTOS },
                label = { Text("Fotoğraf ($photoCount)", fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = GeminiBlue.copy(alpha = 0.2f),
                    selectedLabelColor = GeminiBlue,
                    labelColor = TextSecondary
                ),
                modifier = Modifier.testTag("filter_photos_chip")
            )
            FilterChip(
                selected = activeFilter == GalleryFilter.VIDEOS,
                onClick = { activeFilter = GalleryFilter.VIDEOS },
                label = { Text("Video ($videoCount)", fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = GeminiPurple.copy(alpha = 0.2f),
                    selectedLabelColor = GeminiPurple,
                    labelColor = TextSecondary
                ),
                modifier = Modifier.testTag("filter_videos_chip")
            )
        }

        // Üst Araç Çubuğu
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelectionMode) {
                Text(
                    text = "${selectedIds.size} öğe seçildi",
                    color = GeminiCyan,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            selectedIds = if (selectedIds.size == filteredItems.size) {
                                emptySet()
                            } else {
                                filteredItems.map { it.id }.toSet()
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.SelectAll,
                            contentDescription = "Tümünü Seç",
                            tint = GeminiCyan
                        )
                    }
                    IconButton(
                        onClick = {
                            isSelectionMode = false
                            selectedIds = emptySet()
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Seçimi İptal Et",
                            tint = TextSecondary
                        )
                    }
                }
            } else {
                Text(
                    text = "${filteredItems.size} dosya • Gizli Galeri",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (filteredItems.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { onExportBatch(filteredItems) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, GeminiGreen.copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiGreen),
                            modifier = Modifier.testTag("export_all_gallery_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Tümünü Aktar", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }

                        IconButton(
                            onClick = { isSelectionMode = true },
                            modifier = Modifier.testTag("toggle_select_mode_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Çoklu Seçim",
                                tint = GeminiCyan
                            )
                        }
                    }

                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("refresh_gallery_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Galeriyi Yenile",
                            tint = GeminiCyan
                        )
                    }
                }
            }
        }

        // Seçim Modu Alt Eylem Barı
        if (isSelectionMode && selectedIds.isNotEmpty()) {
            val selectedItems = filteredItems.filter { it.id in selectedIds }
            Surface(
                color = DarkSurfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            onExportBatch(selectedItems)
                            isSelectionMode = false
                            selectedIds = emptySet()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiGreen),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("batch_export_button")
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, tint = Color.Black, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Galeriye Aktar (${selectedItems.size})", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            onDeleteBatch(selectedItems)
                            isSelectionMode = false
                            selectedIds = emptySet()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GeminiRed),
                        modifier = Modifier.testTag("batch_delete_button")
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Seçilenleri Sil", tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Sil", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        if (filteredItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = if (activeFilter == GalleryFilter.VIDEOS) Icons.Default.Videocam else Icons.Default.PhotoLibrary,
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(64.dp)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = when (activeFilter) {
                            GalleryFilter.ALL -> "Henüz yakalanan bir fotoğraf veya video yok."
                            GalleryFilter.PHOTOS -> "Henüz yakalanan bir ekran görüntüsü yok."
                            GalleryFilter.VIDEOS -> "Henüz kaydedilen bir sessiz video yok."
                        },
                        color = TextPrimary,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Güç tuşuna 1 kez basılı tutarak ekran görüntüsü alabilir veya 2 kez hızlıca basarak sessiz video başlatıp durdurabilirsiniz.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 17.sp
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 156.dp),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filteredItems, key = { it.id }) { item ->
                    val isSelected = item.id in selectedIds
                    GalleryMediaCard(
                        item = item,
                        isSelectionMode = isSelectionMode,
                        isSelected = isSelected,
                        onClick = {
                            if (isSelectionMode) {
                                selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                            } else {
                                onOpenViewer(item, filteredItems)
                            }
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (isSelectionMode) {
                                selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                            } else {
                                longPressedItem = item
                            }
                        },
                        onExportToGallery = { onExportSingle(item) },
                        onShare = { onShare(item) },
                        onDelete = { onDeleteSingle(item) }
                    )
                }
            }
        }
    }

    // Öğeye Basılı Tutunca Açılan Hızlı Seçenekler Menüsü
    longPressedItem?.let { actionItem ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { longPressedItem = null },
            sheetState = sheetState,
            containerColor = DarkSurface,
            contentColor = TextPrimary
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AsyncImage(
                        model = actionItem.thumbnailUri ?: actionItem.uri,
                        contentDescription = actionItem.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (actionItem.isVideo) "Sessiz Video Kaydı" else "Ekran Görüntüsü",
                            color = TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(actionItem.dateAdded * 1000))} • ${formatFileSize(actionItem.sizeBytes)}",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = DarkBorder)
                Spacer(modifier = Modifier.height(8.dp))

                LongPressMenuActionRow(
                    icon = Icons.Default.Download,
                    iconTint = GeminiGreen,
                    title = "Telefon Galerisine Kaydet",
                    subtitle = "Cihazın normal Fotoğraflar/Videolar galerisine kopyalar",
                    testTag = "sheet_export_item",
                    onClick = {
                        longPressedItem = null
                        onExportSingle(actionItem)
                    }
                )

                LongPressMenuActionRow(
                    icon = Icons.Default.Share,
                    iconTint = GeminiCyan,
                    title = "Paylaş",
                    subtitle = "Başka bir uygulamaya gönder",
                    testTag = "sheet_share_item",
                    onClick = {
                        longPressedItem = null
                        onShare(actionItem)
                    }
                )

                LongPressMenuActionRow(
                    icon = Icons.Default.CheckCircle,
                    iconTint = GeminiPurple,
                    title = "Birden Fazla Öğe Seç",
                    subtitle = "Toplu silme veya toplu galeriye aktarma için seç",
                    testTag = "sheet_multiselect_item",
                    onClick = {
                        longPressedItem = null
                        isSelectionMode = true
                        selectedIds = setOf(actionItem.id)
                    }
                )

                LongPressMenuActionRow(
                    icon = Icons.Default.Delete,
                    iconTint = GeminiRed,
                    title = "Sil",
                    subtitle = "Bu dosyayı uygulama galerisinden kalıcı olarak kaldırır",
                    textColor = GeminiRed,
                    testTag = "sheet_delete_item",
                    onClick = {
                        longPressedItem = null
                        onDeleteSingle(actionItem)
                    }
                )
            }
        }
    }
}

@Composable
private fun LongPressMenuActionRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    textColor: Color = TextPrimary,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(iconTint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = textColor,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Text(
                    text = subtitle,
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryMediaCard(
    item: CapturedMediaItem,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onExportToGallery: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        border = BorderStroke(
            width = if (isSelected) 2.dp else 1.dp,
            color = if (isSelected) GeminiCyan else DarkBorder
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .testTag("gallery_card_${item.id}")
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.85f)
                    .background(Color.Black)
            ) {
                AsyncImage(
                    model = item.thumbnailUri ?: item.uri,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Tür / Süre Rozeti
                if (item.isVideo) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.65f))
                            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = "Videoyu Oynat",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.78f))
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Videocam,
                            contentDescription = null,
                            tint = GeminiPurple,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = formatDurationMs(item.durationMs),
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "JPG",
                            color = GeminiCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Seçim Kutusu
                if (isSelectionMode) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (isSelected) GeminiCyan else Color.Black.copy(alpha = 0.6f))
                            .border(1.5.dp, if (isSelected) GeminiCyan else Color.White, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Seçildi",
                                tint = Color.Black,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
                            .format(Date(item.dateAdded * 1000)),
                        fontSize = 11.sp,
                        color = TextPrimary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = formatFileSize(item.sizeBytes),
                        fontSize = 10.sp,
                        color = TextSecondary
                    )
                }

                if (!isSelectionMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onExportToGallery,
                            modifier = Modifier.testTag("export_item_${item.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Telefon Galerisine Aktar",
                                tint = GeminiGreen,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(
                            onClick = onShare,
                            modifier = Modifier.testTag("share_item_${item.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = "Paylaş",
                                tint = GeminiCyan,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier.testTag("delete_item_${item.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Sil",
                                tint = GeminiRed,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FullscreenGalleryViewer(
    items: List<CapturedMediaItem>,
    initialItem: CapturedMediaItem,
    onDismiss: () -> Unit,
    onShare: (CapturedMediaItem) -> Unit,
    onExportToGallery: suspend (CapturedMediaItem) -> Boolean,
    onDelete: (CapturedMediaItem) -> Unit
) {
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val startIndex = remember(initialItem.id, items) {
        items.indexOfFirst { it.id == initialItem.id }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { items.size })
    val currentItem = items.getOrNull(pagerState.currentPage) ?: items.first()
    var isExporting by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        // Sistem durum ve gezinti çubuklarını gerçek fotoğraf galerisi gibi gizle
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            val controller = window?.let { WindowInsetsControllerCompat(it, view) }
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
            }
            controller?.apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }

        BackHandler(onBack = onDismiss)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            // Kenardan kenara tam ekran kaydırılabilir görüntüleyici
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val pageItem = items[page]
                val isActive = pagerState.currentPage == page
                if (pageItem.isVideo) {
                    InAppVideoPlayer(
                        item = pageItem,
                        isActivePage = isActive,
                        showControls = showControls,
                        onToggleControls = { showControls = !showControls },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    ZoomableImageViewer(
                        item = pageItem,
                        onSingleTap = { showControls = !showControls },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // Üst Başlık Çubuğu (Ekrana dokununca gizlenir / açılır)
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.testTag("viewer_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Geri Dön",
                                    tint = Color.White
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${pagerState.currentPage + 1} / ${items.size} • ${if (currentItem.isVideo) "Video" else "Fotoğraf"}",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(currentItem.dateAdded * 1000))} • ${formatFileSize(currentItem.sizeBytes)}",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (currentItem.isVideo) {
                            IconButton(
                                onClick = {
                                    try {
                                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(currentItem.uri, "video/mp4")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(viewIntent, "Dış Oynatıcıda Aç"))
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "Dış oynatıcı açılamadı.", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Dış Oynatıcıda Aç",
                                    tint = GeminiCyan
                                )
                            }
                        }
                    }
                }
            }

            // Alt Eylem Çubuğu (Ekrana dokununca gizlenir / açılır)
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                if (!isExporting) {
                                    scope.launch {
                                        isExporting = true
                                        val ok = onExportToGallery(currentItem)
                                        isExporting = false
                                        Toast.makeText(
                                            context,
                                            if (ok) "✓ Telefon galerisine aktarıldı!" else "Galeriye aktarılamadı.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = GeminiGreen),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("viewer_export_button")
                        ) {
                            if (isExporting) {
                                CircularProgressIndicator(
                                    color = Color.Black,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    tint = Color.Black,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isExporting) "Aktarılıyor..." else "Galeriye Aktar",
                                color = Color.Black,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }

                        OutlinedButton(
                            onClick = { onShare(currentItem) },
                            border = BorderStroke(1.dp, GeminiCyan),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GeminiCyan),
                            modifier = Modifier.testTag("viewer_share_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "Paylaş", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Paylaş", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }

                        IconButton(
                            onClick = { onDelete(currentItem) },
                            modifier = Modifier.testTag("viewer_delete_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Medyayı Sil",
                                tint = GeminiRed
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImageViewer(
    item: CapturedMediaItem,
    onSingleTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }

    Box(
        modifier = modifier
            .background(Color.Black)
            .pointerInput(item.id) {
                detectTapGestures(
                    onTap = { onSingleTap() },
                    onDoubleTap = {
                        if (scale > 1.2f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            }
            .pointerInput(item.id) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(1f, 4f)
                    scale = newScale
                    if (newScale > 1f) {
                        val maxOffsetX = (size.width * (newScale - 1f)) / 2f
                        val maxOffsetY = (size.height * (newScale - 1f)) / 2f
                        offset = Offset(
                            x = (offset.x + pan.x).coerceIn(-maxOffsetX, maxOffsetX),
                            y = (offset.y + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                        )
                    } else {
                        offset = Offset.Zero
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = item.uri,
            contentDescription = item.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
        )
    }
}

@Composable
private fun InAppVideoPlayer(
    item: CapturedMediaItem,
    isActivePage: Boolean,
    showControls: Boolean,
    onToggleControls: () -> Unit,
    modifier: Modifier = Modifier
) {
    var videoViewRef by remember(item.id) { mutableStateOf<VideoView?>(null) }
    var isPrepared by remember(item.id) { mutableStateOf(false) }
    var isPlaying by remember(item.id) { mutableStateOf(false) }
    var isCompleted by remember(item.id) { mutableStateOf(false) }
    var hasError by remember(item.id) { mutableStateOf(false) }
    var currentPosMs by remember(item.id) { mutableIntStateOf(0) }
    var totalDurationMs by remember(item.id) { mutableIntStateOf(item.durationMs.toInt().coerceAtLeast(1000)) }
    var isSeeking by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(isActivePage, isPrepared) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (isPrepared) {
            if (isActivePage && !hasError) {
                if (!vv.isPlaying && !isCompleted) {
                    vv.start()
                    isPlaying = true
                }
            } else if (!isActivePage && vv.isPlaying) {
                vv.pause()
                isPlaying = false
            }
        }
    }

    LaunchedEffect(isPlaying, isPrepared, isSeeking) {
        while (isPlaying && isPrepared) {
            if (!isSeeking) {
                val vv = videoViewRef
                if (vv != null) {
                    try {
                        currentPosMs = vv.currentPosition.coerceAtLeast(0)
                    } catch (ignored: Exception) {}
                }
            }
            delay(200)
        }
    }

    DisposableEffect(item.id) {
        onDispose {
            try {
                videoViewRef?.stopPlayback()
            } catch (ignored: Exception) {}
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        if (hasError) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Videocam,
                    contentDescription = null,
                    tint = GeminiRed,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Bu video dahili oynatıcıda açılamadı.",
                    color = TextPrimary,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        val path = item.file?.absolutePath
                        if (path != null) {
                            setVideoPath(path)
                        } else {
                            setVideoURI(item.uri)
                        }
                        setOnPreparedListener { mp: MediaPlayer ->
                            isPrepared = true
                            hasError = false
                            val dur = mp.duration.coerceAtLeast(1)
                            totalDurationMs = dur
                            if (isActivePage) {
                                start()
                                isPlaying = true
                                isCompleted = false
                            }
                        }
                        setOnCompletionListener {
                            isPlaying = false
                            isCompleted = true
                            currentPosMs = totalDurationMs
                        }
                        setOnErrorListener { _, _, _ ->
                            hasError = true
                            isPlaying = false
                            true
                        }
                        videoViewRef = this
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(onClick = onToggleControls)
            )

            if (!isPrepared) {
                CircularProgressIndicator(color = GeminiCyan)
            } else if (!isPlaying) {
                IconButton(
                    onClick = {
                        val vv = videoViewRef
                        if (vv != null && isPrepared && !hasError) {
                            if (isCompleted) {
                                vv.seekTo(0)
                                isCompleted = false
                            }
                            vv.start()
                            isPlaying = true
                        }
                    },
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.65f))
                            .border(1.5.dp, GeminiCyan, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isCompleted) Icons.Default.Replay else Icons.Default.PlayArrow,
                            contentDescription = "Oynat",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
            }
        }

        // Özel Video Kontrol Çubuğu (Alt eylem çubuğunun hemen üstünde yüzer, dokununca gizlenir)
        AnimatedVisibility(
            visible = !hasError && showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp)
                .padding(bottom = 72.dp)
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            val vv = videoViewRef ?: return@IconButton
                            if (!isPrepared) return@IconButton
                            if (vv.isPlaying) {
                                vv.pause()
                                isPlaying = false
                            } else {
                                if (isCompleted) {
                                    vv.seekTo(0)
                                    isCompleted = false
                                }
                                vv.start()
                                isPlaying = true
                            }
                        },
                        modifier = Modifier.testTag("video_play_pause_button")
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Duraklat" else "Oynat",
                            tint = GeminiCyan
                        )
                    }

                    Text(
                        text = formatDurationMs(currentPosMs.toLong()),
                        color = TextPrimary,
                        fontSize = 11.sp
                    )

                    Slider(
                        value = currentPosMs.toFloat().coerceIn(0f, totalDurationMs.toFloat()),
                        onValueChange = { value ->
                            isSeeking = true
                            currentPosMs = value.toInt()
                        },
                        onValueChangeFinished = {
                            videoViewRef?.seekTo(currentPosMs)
                            isCompleted = false
                            isSeeking = false
                        },
                        valueRange = 0f..totalDurationMs.toFloat().coerceAtLeast(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = GeminiCyan,
                            activeTrackColor = GeminiPurple,
                            inactiveTrackColor = DarkBorder
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )

                    Text(
                        text = formatDurationMs(totalDurationMs.toLong()),
                        color = TextSecondary,
                        fontSize = 11.sp
                    )

                    IconButton(
                        onClick = {
                            val vv = videoViewRef ?: return@IconButton
                            if (isPrepared) {
                                vv.seekTo(0)
                                currentPosMs = 0
                                isCompleted = false
                                vv.start()
                                isPlaying = true
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Replay,
                            contentDescription = "Baştan Oynat",
                            tint = TextSecondary
                        )
                    }
                }
            }
        }
    }
}

private fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", min, sec)
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}
