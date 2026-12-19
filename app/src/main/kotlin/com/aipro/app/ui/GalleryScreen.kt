package com.aipro.app.ui

import android.net.Uri
import android.util.Size
import android.view.ViewGroup
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aipro.app.CameraUiState
import com.aipro.app.CameraViewModel
import com.aipro.app.GalleryItem
import com.aipro.app.GalleryMediaType
import com.aipro.app.EraseMaskPoint
import com.aipro.app.EraseMaskStroke
import com.aipro.camera.video.VideoTone
import com.aipro.common.ShootingPurpose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** MediaStore-backed gallery for the app's Original and Enhanced albums. */
@Composable
fun GalleryScreen(state: CameraUiState, vm: CameraViewModel) {
    val selected = state.selectedGalleryItem
    val editorScrollState = rememberScrollState()
    val lutPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importVideoLut)
    }
    Column(
        Modifier.fillMaxSize().background(Color.Black).then(
            if (selected != null) Modifier.verticalScroll(editorScrollState) else Modifier,
        ),
    ) {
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
            var showProGrade by remember(selected.uri) { mutableStateOf(selected.flatLogStyle) }
            var exposureEv by remember(selected.uri) { mutableFloatStateOf(0f) }
            var blackPoint by remember(selected.uri) { mutableFloatStateOf(0f) }
            var whitePoint by remember(selected.uri) { mutableFloatStateOf(1f) }
            var hueShift by remember(selected.uri) { mutableFloatStateOf(0f) }
            var vibrance by remember(selected.uri) { mutableFloatStateOf(0f) }
            var liftRed by remember(selected.uri) { mutableFloatStateOf(0f) }
            var liftGreen by remember(selected.uri) { mutableFloatStateOf(0f) }
            var liftBlue by remember(selected.uri) { mutableFloatStateOf(0f) }
            var gammaRed by remember(selected.uri) { mutableFloatStateOf(1f) }
            var gammaGreen by remember(selected.uri) { mutableFloatStateOf(1f) }
            var gammaBlue by remember(selected.uri) { mutableFloatStateOf(1f) }
            var gainRed by remember(selected.uri) { mutableFloatStateOf(1f) }
            var gainGreen by remember(selected.uri) { mutableFloatStateOf(1f) }
            var gainBlue by remember(selected.uri) { mutableFloatStateOf(1f) }
            var slowMotionSpeed by remember(selected.uri) { mutableFloatStateOf(1.0f) }
            var videoUpscale2x by remember(selected.uri) { mutableStateOf(false) }
            var photoAiMood by remember(selected.uri) { mutableStateOf(ShootingPurpose.AUTO) }
            var videoDeblur by remember(selected.uri) { mutableStateOf(false) }
            var videoAutoTone by remember(selected.uri) { mutableStateOf(!selected.flatLogStyle && !selected.hdrSource) }
            val restrictedMaster = selected.flatLogStyle || selected.hdrSource
            var eraseMode by remember(selected.uri) { mutableStateOf(false) }
            val eraseStrokes = remember(selected.uri) { mutableStateListOf<EraseMaskStroke>() }
            var eraseViewportWidth by remember(selected.uri) { mutableFloatStateOf(0f) }
            var eraseViewportHeight by remember(selected.uri) { mutableFloatStateOf(0f) }

            GalleryDetail(
                item = selected,
                modifier = Modifier.fillMaxWidth().height(320.dp),
                maskMode = eraseMode,
                maskStrokes = eraseStrokes,
                onStrokeFinished = { eraseStrokes.add(it) },
                onViewportSize = { width, height ->
                    eraseViewportWidth = width.toFloat()
                    eraseViewportHeight = height.toFloat()
                },
            )
            Text(
                "${selected.width}×${selected.height} · ${selected.relativePath}",
                color = Color(0xFFBBBBBB),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
            )
            if (selected.type == GalleryMediaType.VIDEO) {
                if (restrictedMaster) {
                    Text(
                        if (selected.hdrSource) {
                            "HDR 원본 · 현재 편집 파이프라인은 SDR만 출력해. HDR 원본을 보존하고 SDR 변환 편집을 잠갔어."
                        } else {
                            "Flat/LOG 스타일 원본 · Pro 색상 보정만 허용. 자동 톤·슬로모션·AI 업스케일·디블러는 잠김."
                        },
                        color = Color(0xFFFFD166),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    )
                } else {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (videoAutoTone) "AI 자동 색상 ✓" else "AI 자동 색상",
                        color = if (videoAutoTone) Color(0xFFFFD166) else Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable { videoAutoTone = !videoAutoTone }.padding(7.dp),
                    )
                }
                if (videoAutoTone) {
                    Text(
                        "대표 프레임을 분석해 장면별 대비·채도·색온도·선명도를 자동 설정합니다.",
                        color = Color(0xFFBBBBBB),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                }
                Text("스무스 슬로모션", color = Color.White, fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    listOf(1.0f, 0.5f, 0.25f, 0.1f, 0.05f).forEach { speed ->
                        Text(
                            if (speed == 1f) "1×" else "${speed}×",
                            color = if (slowMotionSpeed == speed) Color(0xFFFFD166) else Color.White,
                            fontSize = 11.sp,
                            modifier = Modifier.clickable { slowMotionSpeed = speed }.padding(6.dp),
                        )
                    }
                }
                if (slowMotionSpeed < 0.999f) {
                    Text(
                        if (vm.isFrameInterpolationReady()) {
                            "로컬 AI 모델로 중간 프레임 생성 · 출력은 ${selected.width}×${selected.height} · 오디오는 제외"
                        } else {
                            "FRAME_INTERPOLATION 모델 필요: 두 RGB 프레임 입력, RGB 중간 프레임 출력"
                        },
                        color = Color(0xFFFFD166),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (videoUpscale2x) "AI 2x 업스케일 ✓" else "AI 2x 업스케일",
                        color = if (videoUpscale2x) Color(0xFFFFD166) else Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable {
                            videoUpscale2x = !videoUpscale2x
                            if (videoUpscale2x) slowMotionSpeed = 1f
                        }.padding(7.dp),
                    )
                }
                if (videoUpscale2x) {
                    Text(
                        if (vm.isVideoUpscaleReady()) {
                            "로컬 초해상도 모델 사용 · FHD 이하 입력만 4K 출력으로 생성 가능"
                        } else {
                            "SUPER_RESOLUTION 2x 모델 설치 필요 · 원본 FHD 이하 권장"
                        },
                        color = Color(0xFFFFD166),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (videoDeblur) "AI 뭉개짐 보정 ✓" else "AI 뭉개짐 보정",
                        color = if (videoDeblur) Color(0xFFFFD166) else Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable { videoDeblur = !videoDeblur }.padding(7.dp),
                    )
                }
                if (videoDeblur) {
                    Text(
                        if (vm.isVideoDeblurReady()) {
                            "FHD 이하 프레임을 로컬 DEBLUR 모델로 복원 · 원본 영상은 유지"
                        } else {
                            "DEBLUR 단일 입력 모델 설치 필요 · AI 처리 메뉴에서 모델 설치"
                        },
                        color = Color(0xFFFFD166),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                }
                }
                if (!selected.hdrSource) {
                    Text(
                        "GPU 3D LUT (.cube)",
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "LUT 가져오기",
                            color = Color(0xFFFFD166),
                            fontSize = 10.sp,
                            modifier = Modifier.clickable {
                                lutPicker.launch(arrayOf("*/*", "text/plain", "application/octet-stream"))
                            }.padding(7.dp),
                        )
                        Text(
                            "사용 안 함",
                            color = if (state.selectedVideoLutPath == null) Color(0xFFFFD166) else Color.White,
                            fontSize = 10.sp,
                            modifier = Modifier.clickable { vm.selectVideoLut(null) }.padding(7.dp),
                        )
                    }
                    if (state.installedVideoLuts.isEmpty()) {
                        Text(
                            "설치된 LUT 없음 · 3D .cube 파일을 가져오면 GPU에서 프레임별 적용",
                            color = Color(0xFFAAAAAA),
                            fontSize = 9.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                        )
                    } else {
                        state.installedVideoLuts.forEach { lut ->
                            Text(
                                if (state.selectedVideoLutPath == lut.path) "✓ ${lut.displayName}" else lut.displayName,
                                color = if (state.selectedVideoLutPath == lut.path) Color(0xFFFFD166) else Color.White,
                                fontSize = 10.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { vm.selectVideoLut(lut.path) }
                                    .padding(horizontal = 14.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Text(
                        "LUT는 SDR 보정 출력에 GPU 적용돼. 원본 파일은 수정하지 않아.",
                        color = Color(0xFF999999),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                }
            }
            if (selected.type == GalleryMediaType.PHOTO) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = {
                        eraseMode = !eraseMode
                    }) {
                        Text(if (eraseMode) "마스크 완료" else "AI 지우개")
                    }
                    if (eraseMode) {
                        Button(onClick = { eraseStrokes.clear() }) { Text("마스크 지우기") }
                    }
                }
                if (eraseMode) {
                    Text(
                        if (vm.isLocalObjectRemovalReady()) {
                            "지울 부분을 손가락으로 칠해. 흰색으로 표시한 영역을 로컬 인페인팅 모델이 교체해."
                        } else {
                            "AI 지우개 모델이 설치되지 않았어. AI 처리 메뉴에서 이미지 입력 + 단일 채널 마스크 입력을 받는 OBJECT_REMOVAL 모델을 설치해야 해."
                        },
                        color = Color(0xFFFFD166),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                    )
                    Button(
                        onClick = {
                            vm.eraseGalleryItem(
                                item = selected,
                                strokes = eraseStrokes.toList(),
                                viewportWidth = eraseViewportWidth,
                                viewportHeight = eraseViewportHeight,
                                brushWidthPx = 42f,
                            )
                        },
                        enabled = vm.isLocalObjectRemovalReady() && eraseStrokes.isNotEmpty() &&
                            eraseViewportWidth > 0f && eraseViewportHeight > 0f,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
                    ) { Text("선택 영역 AI 지우기") }
                } else {
                    Text(
                        "AI 분위기 보정 스타일",
                        color = Color(0xFFCCCCCC),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(start = 14.dp, top = 5.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        listOf(
                            ShootingPurpose.AUTO to "자동",
                            ShootingPurpose.PORTRAIT to "인물",
                            ShootingPurpose.LANDSCAPE to "풍경",
                            ShootingPurpose.URBAN to "도시",
                        ).forEach { (purpose, label) ->
                            Text(
                                label,
                                color = if (photoAiMood == purpose) Color(0xFFFFD166) else Color.White,
                                fontSize = 10.sp,
                                modifier = Modifier.clickable { photoAiMood = purpose }.padding(6.dp),
                            )
                        }
                    }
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
                }
            } else {
                if (!selected.flatLogStyle) {
                    EditorSlider("노출", brightness, -0.3f..0.3f) { brightness = it }
                    EditorSlider("대비", contrast, 0.5f..1.8f) { contrast = it }
                    EditorSlider("채도", saturation, 0f..2f) { saturation = it }
                    EditorSlider("선명도", sharpen, 0f..1.5f) { sharpen = it }
                    EditorSlider("색온도", temperature, -1f..1f) { temperature = it }
                    EditorSlider("그림자", shadows, -1f..1f) { shadows = it }
                    EditorSlider("하이라이트", highlights, -1f..1f) { highlights = it }
                    EditorSlider("감마", gamma, 0.5f..2f) { gamma = it }
                } else {
                    Text(
                        "Flat/LOG 스타일 원본: Pro 색상 보정 도구만 사용 가능",
                        color = Color(0xFFFFD166),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    )
                }
                if (!selected.flatLogStyle) {
                    Text(
                        if (showProGrade) "Pro 컬러 옵션 닫기" else "Pro 컬러 보정",
                        color = Color(0xFFFFD166),
                        fontSize = 11.sp,
                        modifier = Modifier.clickable { showProGrade = !showProGrade }
                            .padding(horizontal = 14.dp, vertical = 5.dp),
                    )
                }
                if (showProGrade || selected.flatLogStyle) {
                    EditorSlider("노출 EV", exposureEv, -4f..4f) { exposureEv = it }
                    EditorSlider("블랙 레벨", blackPoint, 0f..0.35f) { blackPoint = it }
                    EditorSlider("화이트 레벨", whitePoint, 0.65f..1f) { whitePoint = it }
                    EditorSlider("색상 각도", hueShift, -180f..180f) { hueShift = it }
                    EditorSlider("비브런스", vibrance, -1f..1f) { vibrance = it }
                    Text("Lift · 그림자 RGB", color = Color(0xFFCCCCCC), fontSize = 10.sp,
                        modifier = Modifier.padding(start = 14.dp, top = 5.dp))
                    EditorSlider("Lift R", liftRed, -0.25f..0.25f) { liftRed = it }
                    EditorSlider("Lift G", liftGreen, -0.25f..0.25f) { liftGreen = it }
                    EditorSlider("Lift B", liftBlue, -0.25f..0.25f) { liftBlue = it }
                    Text("Gamma · 중간톤 RGB", color = Color(0xFFCCCCCC), fontSize = 10.sp,
                        modifier = Modifier.padding(start = 14.dp, top = 5.dp))
                    EditorSlider("Gamma R", gammaRed, 0.5f..2f) { gammaRed = it }
                    EditorSlider("Gamma G", gammaGreen, 0.5f..2f) { gammaGreen = it }
                    EditorSlider("Gamma B", gammaBlue, 0.5f..2f) { gammaBlue = it }
                    Text("Gain · 하이라이트 RGB", color = Color(0xFFCCCCCC), fontSize = 10.sp,
                        modifier = Modifier.padding(start = 14.dp, top = 5.dp))
                    EditorSlider("Gain R", gainRed, 0.5f..1.8f) { gainRed = it }
                    EditorSlider("Gain G", gainGreen, 0.5f..1.8f) { gainGreen = it }
                    EditorSlider("Gain B", gainBlue, 0.5f..1.8f) { gainBlue = it }
                }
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
                                isProGrade = selected.flatLogStyle,
                                videoTone = VideoTone(
                                    contrast = contrast,
                                    saturation = saturation,
                                    sharpen = sharpen,
                                    brightness = brightness,
                                    temperature = temperature,
                                    shadows = shadows,
                                    highlights = highlights,
                                    gamma = gamma,
                                    exposureEv = exposureEv,
                                    blackPoint = blackPoint,
                                    whitePoint = whitePoint,
                                    hueShift = hueShift,
                                    vibrance = vibrance,
                                    liftRed = liftRed,
                                    liftGreen = liftGreen,
                                    liftBlue = liftBlue,
                                    gammaRed = gammaRed,
                                    gammaGreen = gammaGreen,
                                    gammaBlue = gammaBlue,
                                    gainRed = gainRed,
                                    gainGreen = gainGreen,
                                    gainBlue = gainBlue,
                                    lutFilePath = state.selectedVideoLutPath,
                                ),
                                slowMotionSpeed = slowMotionSpeed,
                                aiUpscale2x = videoUpscale2x,
                                aiDeblur = videoDeblur,
                                aiAutoTone = videoAutoTone,
                            )
                        }
                    },
                    enabled = selected.type == GalleryMediaType.PHOTO ||
                        (selected.flatLogStyle && !selected.hdrSource) ||
                        (!selected.hdrSource &&
                            (slowMotionSpeed >= 0.999f || vm.isFrameInterpolationReady()) &&
                            (!videoUpscale2x || vm.isVideoUpscaleReady()) &&
                            (!videoDeblur || vm.isVideoDeblurReady())),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        if (selected.type == GalleryMediaType.VIDEO && slowMotionSpeed < 0.999f) "AI 슬로우모션"
                        else "수동 보정 저장",
                    )
                }
                if (!selected.flatLogStyle && !selected.hdrSource) {
                    Button(
                        onClick = {
                            vm.enhanceGalleryItem(
                                selected,
                                photoPurpose = if (selected.type == GalleryMediaType.PHOTO) photoAiMood else null,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (selected.type == GalleryMediaType.PHOTO) "AI 분위기 보정" else "기본 보정")
                    }
                }
            }
            Text(
                "원본은 그대로 보존됩니다. 사진은 현재 앱이 지원하는 크기(긴 변 최대 4096px)로 수동 색보정 사본을 만들고, " +
                    "원본은 보존되고 결과가 별도 저장됩니다. Flat/LOG는 Pro 색보정만, HDR은 현재 SDR 편집을 잠급니다.",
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
private fun GalleryDetail(
    item: GalleryItem,
    modifier: Modifier = Modifier,
    maskMode: Boolean = false,
    maskStrokes: List<EraseMaskStroke> = emptyList(),
    onStrokeFinished: (EraseMaskStroke) -> Unit = {},
    onViewportSize: (Int, Int) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    Box(modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
        if (item.type == GalleryMediaType.PHOTO) {
            val previewBitmap by produceState<android.graphics.Bitmap?>(null, item.uri) {
                // Never decode the full-resolution original into the editor view. Flip 6 50 MP
                // images can exceed the app's practical bitmap memory budget when opened directly.
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.loadThumbnail(
                            Uri.parse(item.uri),
                            Size(2048, 2048),
                            null,
                        )
                    }.getOrNull()
                }
            }
            Box(Modifier.fillMaxSize()) {
                previewBitmap?.let { bitmap ->
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (maskMode) {
                    var activeStroke by remember(item.uri) { mutableStateOf<EraseMaskStroke?>(null) }
                    Canvas(
                        Modifier.fillMaxSize()
                            .onSizeChanged { onViewportSize(it.width, it.height) }
                            .pointerInput(item.uri, maskMode) {
                                detectDragGestures(
                                    onDragStart = { offset ->
                                        activeStroke = EraseMaskStroke(listOf(EraseMaskPoint(offset.x, offset.y)))
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val point = EraseMaskPoint(change.position.x, change.position.y)
                                        val old = activeStroke ?: EraseMaskStroke(emptyList())
                                        activeStroke = old.copy(points = old.points + point)
                                    },
                                    onDragEnd = {
                                        activeStroke?.takeIf { it.points.isNotEmpty() }?.let(onStrokeFinished)
                                        activeStroke = null
                                    },
                                    onDragCancel = { activeStroke = null },
                                )
                            },
                    ) {
                        val brushWidth = 42f
                        (maskStrokes + listOfNotNull(activeStroke)).forEach { stroke ->
                            val points = stroke.points
                            if (points.size == 1) {
                                drawCircle(
                                    color = Color(0xCCFFFFFF),
                                    radius = brushWidth / 2f,
                                    center = Offset(points[0].x, points[0].y),
                                )
                            } else {
                                points.zipWithNext().forEach { (a, b) ->
                                    drawLine(
                                        color = Color(0xCCFFFFFF),
                                        start = Offset(a.x, a.y),
                                        end = Offset(b.x, b.y),
                                        strokeWidth = brushWidth,
                                        cap = StrokeCap.Round,
                                    )
                                }
                            }
                        }
                    }
                }
            }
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
                        // Start playback in the editor; a paused first frame is not a usable preview.
                        setOnPreparedListener { player ->
                            player.seekTo(1)
                            start()
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
