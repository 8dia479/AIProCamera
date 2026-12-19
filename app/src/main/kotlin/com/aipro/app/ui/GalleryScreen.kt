package com.aipro.app.ui

import android.net.Uri
import android.util.Size
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aipro.app.CameraUiState
import com.aipro.app.CameraViewModel
import com.aipro.app.GalleryItem
import com.aipro.app.GalleryMediaType
import com.aipro.camera.video.VideoTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** MediaStore-backed gallery for the app's Original and Enhanced albums. */
@Composable
fun GalleryScreen(state: CameraUiState, vm: CameraViewModel) {
    val selected = state.selectedGalleryItem
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (selected == null) "AIProCamera 앨범" else selected.displayName,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (selected == null) "닫기" else "뒤로",
                color = Color(0xFFFFD166),
                modifier = Modifier.clickable {
                    if (selected == null) vm.closeGallery() else vm.selectGalleryItem(null)
                }.padding(8.dp),
            )
        }

        if (selected == null) {
            if (state.galleryItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("AIProCamera 앨범에 저장된 사진과 영상이 없습니다.", color = Color.White, fontSize = 13.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(state.galleryItems, key = { it.uri }) { item ->
                        GalleryTile(item) { vm.selectGalleryItem(item) }
                    }
                }
            }
        } else {
            var brightness by remember(selected.uri) { mutableFloatStateOf(0f) }
            var contrast by remember(selected.uri) { mutableFloatStateOf(1f) }
            var saturation by remember(selected.uri) { mutableFloatStateOf(1f) }
            var temperature by remember(selected.uri) { mutableFloatStateOf(0f) }
            var sharpen by remember(selected.uri) { mutableFloatStateOf(0.3f) }
            var shadows by remember(selected.uri) { mutableFloatStateOf(0f) }
            var highlights by remember(selected.uri) { mutableFloatStateOf(0f) }
            var gamma by remember(selected.uri) { mutableFloatStateOf(1f) }

            GalleryDetail(selected, Modifier.weight(1f))
            Text(
                "${selected.width}×${selected.height} · ${selected.relativePath}",
                color = Color(0xFFBBBBBB),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
            )
            if (selected.type == GalleryMediaType.PHOTO) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        "원본" to floatArrayOf(0f, 1f, 1f, 0f),
                        "따뜻" to floatArrayOf(0.02f, 1.05f, 1.08f, 0.45f),
                        "차갑" to floatArrayOf(0f, 1.02f, 1.02f, -0.45f),
                        "필름" to floatArrayOf(-0.01f, 0.92f, 0.82f, 0f),
                        "선명" to floatArrayOf(0f, 1.12f, 1.2f, 0f),
                    ).forEach { (label, values) ->
                        Text(
                            label,
                            color = Color(0xFFFFD166),
                            fontSize = 10.sp,
                            modifier = Modifier.clickable {
                                brightness = values[0]
                                contrast = values[1]
                                saturation = values[2]
                                temperature = values[3]
                            }.padding(vertical = 5.dp),
                        )
                    }
                }
                EditorSlider("밝기", brightness, -0.3f..0.3f) { brightness = it }
                EditorSlider("대비", contrast, 0.65f..1.5f) { contrast = it }
                EditorSlider("채도", saturation, 0f..2f) { saturation = it }
                EditorSlider("색온도", temperature, -1f..1f) { temperature = it }
            } else {
                EditorSlider("노출", brightness, -0.3f..0.3f) { brightness = it }
                EditorSlider("대비", contrast, 0.5f..1.8f) { contrast = it }
                EditorSlider("채도", saturation, 0f..2f) { saturation = it }
                EditorSlider("선명도", sharpen, 0f..1.5f) { sharpen = it }
                EditorSlider("색온도", temperature, -1f..1f) { temperature = it }
                EditorSlider("그림자", shadows, -1f..1f) { shadows = it }
                EditorSlider("하이라이트", highlights, -1f..1f) { highlights = it }
                EditorSlider("감마", gamma, 0.5f..2f) { gamma = it }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (selected.type == GalleryMediaType.PHOTO) {
                            vm.saveManualPhotoColor(selected, brightness, contrast, saturation, temperature)
                        } else {
                            vm.enhanceGalleryItem(
                                selected,
                                VideoTone(
                                    contrast = contrast,
                                    saturation = saturation,
                                    sharpen = sharpen,
                                    brightness = brightness,
                                    temperature = temperature,
                                    shadows = shadows,
                                    highlights = highlights,
                                    gamma = gamma,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("수동 보정 저장") }
                Button(
                    onClick = { vm.enhanceGalleryItem(selected) },
                    modifier = Modifier.weight(1f),
                ) { Text(if (selected.type == GalleryMediaType.PHOTO) "AI 자동 보정" else "기본 보정") }
            }
            Text(
                "원본은 그대로 보존됩니다. 사진은 현재 앱이 지원하는 크기(긴 변 최대 4096px)로 수동 색보정 사본을 만들고, " +
                    "동영상은 GPU 셰이더로 SDR 색조를 렌더링합니다. AI 복원은 설치된 모델에 따라 달라집니다.",
                color = Color(0xFF999999),
                fontSize = 9.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun EditorSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color(0xFFCCCCCC), fontSize = 10.sp, modifier = Modifier.width(62.dp))
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(String.format("%.2f", value), color = Color.White, fontSize = 9.sp, modifier = Modifier.width(36.dp))
    }
}

@Composable
private fun GalleryTile(item: GalleryItem, onClick: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, item.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.loadThumbnail(Uri.parse(item.uri), Size(320, 320), null)
            }.getOrNull()
        }
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).background(Color(0xFF202020)).clickable(onClick = onClick),
    ) {
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = item.displayName,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (item.type == GalleryMediaType.VIDEO) {
            Text(
                "▶",
                color = Color.White,
                fontSize = 22.sp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
            )
        }
    }
}

@Composable
private fun GalleryDetail(item: GalleryItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Box(modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
        if (item.type == GalleryMediaType.PHOTO) {
            AndroidView(
                factory = {
                    ImageView(it).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageURI(Uri.parse(item.uri))
                    }
                },
                update = { view -> if (view.tag != item.uri) {
                    view.setImageURI(Uri.parse(item.uri))
                    view.tag = item.uri
                } },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            AndroidView(
                factory = {
                    VideoView(it).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setMediaController(MediaController(it))
                        setVideoURI(Uri.parse(item.uri))
                        setOnPreparedListener { player -> player.seekTo(1) }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
