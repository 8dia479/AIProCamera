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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
            GalleryDetail(selected, Modifier.weight(1f))
            Spacer(Modifier.height(8.dp))
            Text(
                "${selected.width}×${selected.height} · ${selected.relativePath}",
                color = Color(0xFFBBBBBB),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { vm.enhanceGalleryItem(selected) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (selected.type == GalleryMediaType.PHOTO) "사진 AI 보정" else "동영상 후처리")
                }
            }
            Text(
                "원본 파일은 유지되고 보정 결과가 별도 Enhanced 앨범에 저장됩니다. " +
                    "AI 기능은 설치된 모델과 기기 가속기 지원 범위에 따라 달라집니다.",
                color = Color(0xFF999999),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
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
