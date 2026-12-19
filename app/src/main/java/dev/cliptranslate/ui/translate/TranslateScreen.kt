package dev.cliptranslate.ui.translate

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.cliptranslate.R
import dev.cliptranslate.core.Languages
import dev.cliptranslate.core.MergedTextBlock
import dev.cliptranslate.data.LOCAL_PROVIDER_ID
import dev.cliptranslate.ocr.OcrScript
import dev.cliptranslate.platform.PhotoInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Copy
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.extra.SuperDialog
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val QUICK_LANGUAGE_COUNT = 8

@Composable
fun TranslateScreen(
    onOpenSettings: () -> Unit,
    vm: TranslateViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    var showAllLanguages by rememberSaveable { mutableStateOf(false) }
    var selectedBlock by remember { mutableStateOf<MergedTextBlock?>(null) }
    var showZoomDialog by remember { mutableStateOf(false) }

    // 拍照的输出 uri 要在两次回调之间留住：点「拍照」时建文件、启动相机，回来时才知道往哪读。
    // 用 remember 而不是 rememberSaveable（Uri 需要自定义 Saver），进程被杀后重新拍一张即可。
    var pendingPhotoUri by remember { mutableStateOf<Uri?>(null) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val uri = pendingPhotoUri
        pendingPhotoUri = null
        if (success && uri != null) vm.setImage(uri)
    }
    // 系统照片选择器（Android 13+ 的照片选择器 / 旧版本由系统回落），只交出用户挑中的那一张，
    // 因此不需要任何存储权限。
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.setImage(uri)
    }
    val takePhoto: () -> Unit = {
        val target = PhotoInput.createPhotoTarget(context)
        if (target == null) {
            Toast.makeText(
                context,
                context.getString(R.string.image_translate_camera_failed),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            pendingPhotoUri = target.second
            takePicture.launch(target.second)
        }
    }

    // 首次进入页面：拉一次服务商配置，并自动使用剪贴板内容。
    LaunchedEffect(Unit) {
        vm.refreshProviders()
        vm.refreshClipboard(context)
    }

    // 每次回到前台（切回本应用）都重新读剪贴板；剪贴板有文本且与当前输入不同则自动填入。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshProviders()
                vm.refreshClipboard(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = stringResource(R.string.app_name),
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(imageVector = MiuixIcons.Settings, contentDescription = "设置")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LanguageSection(
                targetCode = state.targetCode,
                onSelect = vm::selectTarget,
                onMore = { showAllLanguages = true },
            )

            ProviderSection(
                state = state,
                onSelectProvider = vm::selectProvider,
                onSelectModel = vm::selectModel,
                onOpenSettings = onOpenSettings,
            )

            TextField(
                value = state.input,
                onValueChange = vm::onInputChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp),
                minLines = 4,
                label = if (state.sourceBitmap != null) {
                    stringResource(R.string.image_translate_input_hint)
                } else {
                    "在此输入要翻译的文本；复制后切回本应用会自动填入"
                },
                useLabelAsPlaceholder = true,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(text = "粘贴", onClick = { vm.pasteFromClipboard(context) })
                TextButton(text = "清空", onClick = vm::clearInput)
                // 只要当前有可用服务商就显示图片入口（PP-OCRv5 预抠字，云端与本地全后端通用）。
                if (state.canImageTranslate) {
                    TextButton(
                        text = stringResource(R.string.image_translate_take_photo),
                        onClick = takePhoto,
                    )
                    TextButton(
                        text = stringResource(R.string.image_translate_pick),
                        onClick = {
                            pickImage.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    )
                }
            }

            // 已选图片：点缩略图移除。缩略图独立于输入框，避免用户以为「清空」会连带丢图。
            state.imageThumbnail?.let { thumbnail ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        bitmap = thumbnail.asImageBitmap(),
                        contentDescription = stringResource(R.string.image_translate_remove),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { vm.clearImage() },
                    )
                    Text(
                        text = stringResource(R.string.image_translate_selected),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            if (state.sourceBitmap != null) {
                SuperDropdown(
                    items = OcrScript.entries.map { it.displayName },
                    selectedIndex = OcrScript.entries.indexOf(state.ocrScript).coerceAtLeast(0),
                    title = stringResource(R.string.image_translate_ocr_script),
                    summary = state.ocrScript.displayName,
                    insideMargin = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                    showValue = false,
                    onSelectedIndexChange = { index ->
                        OcrScript.entries.getOrNull(index)?.let(vm::selectOcrScript)
                    },
                )
            }

            Button(
                onClick = vm::translate,
                // 图片模式下正文可以为空，只要选了图就能走 OCR 原位翻译。
                enabled = !state.isLoading && (state.input.isNotBlank() || state.sourceBitmap != null),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                if (state.isLoading) {
                    // Miuix 的指示器用 size 参数自定尺寸（内部按它布局圆弧），
                    // 用 Modifier.size 强改会把圆弧画偏（「翻译中」圆圈错位）。
                    CircularProgressIndicator(
                        size = 18.dp,
                        strokeWidth = 2.dp,
                        colors = ProgressIndicatorDefaults.progressIndicatorColors(
                            foregroundColor = MiuixTheme.colorScheme.onPrimary,
                            backgroundColor = MiuixTheme.colorScheme.onPrimary,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (state.isLoading) (state.statusMessage ?: "翻译中…") else "翻译")
            }

            state.error?.let { message ->
                Text(
                    text = message,
                    color = MiuixTheme.colorScheme.error,
                    style = MiuixTheme.textStyles.body1,
                )
            }

            val rendered = state.renderedBitmap
            val source = state.sourceBitmap
            if (rendered != null) {
                val displayBitmap = if (state.showOriginalImage && source != null) {
                    source
                } else {
                    rendered
                }
                TranslatedImageSection(
                    bitmap = displayBitmap,
                    showingOriginal = state.showOriginalImage,
                    blocks = state.translatedBlocks,
                    onToggleOriginal = vm::toggleShowOriginal,
                    onZoom = { showZoomDialog = true },
                    onShare = {
                        coroutineScope.launch {
                            val uri = withContext(Dispatchers.IO) {
                                PhotoInput.saveForShare(context, rendered)
                            }
                            if (uri == null) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.image_translate_share_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                shareImageUri(context, uri)
                            }
                        }
                    },
                    onBlockClick = { block -> selectedBlock = block },
                )
            }

            if (state.output.isNotBlank()) {
                ResultSection(
                    output = state.output,
                    onCopy = { copyToClipboard(context, state.output) },
                )
            }
        }

        // Super 系列弹层要放在 Scaffold 内部：popup 由 Scaffold 的 popupHost 托管。
        LanguageDialog(
            show = showAllLanguages,
            current = state.targetCode,
            onSelect = { code ->
                vm.selectTarget(code)
                showAllLanguages = false
            },
            onDismiss = { showAllLanguages = false },
        )

        selectedBlock?.let { block ->
            BlockDetailDialog(
                block = block,
                onCopySource = { copyToClipboard(context, block.sourceText) },
                onCopyTranslated = {
                    copyToClipboard(context, block.translatedText.ifBlank { block.sourceText })
                },
                onDismiss = { selectedBlock = null },
            )
        }

        val zoomSource = state.sourceBitmap
        val zoomRendered = state.renderedBitmap
        val zoomBitmap = if (state.showOriginalImage && zoomSource != null) {
            zoomSource
        } else {
            zoomRendered
        }
        if (showZoomDialog && zoomBitmap != null) {
            ZoomImageDialog(
                bitmap = zoomBitmap,
                onDismiss = { showZoomDialog = false },
            )
        }
    }
}

@Composable
private fun LanguageSection(
    targetCode: String,
    onSelect: (String) -> Unit,
    onMore: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallTitle(text = "目标语言", insideMargin = PaddingValues(0.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Languages.SUPPORTED.take(QUICK_LANGUAGE_COUNT).forEach { (code, name) ->
                Button(
                    onClick = { onSelect(code) },
                    colors = if (code == targetCode) {
                        ButtonDefaults.buttonColorsPrimary()
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    minWidth = 0.dp,
                    insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(name)
                }
            }
            Button(
                onClick = onMore,
                colors = ButtonDefaults.buttonColors(),
                minWidth = 0.dp,
                insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text("更多")
            }
        }
    }
}

@Composable
private fun ProviderSection(
    state: TranslateUiState,
    onSelectProvider: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val provider = state.currentProvider
    if (provider == null) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.errorContainer),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "未配置服务商，去设置添加",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = "需要先添加一个 OpenAI 兼容服务商（baseUrl + apiKey）才能翻译。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onErrorContainer,
                )
                Button(
                    onClick = onOpenSettings,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("去设置添加")
                }
            }
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.providers.size > 1) {
            SuperDropdown(
                items = state.providers.map { providerLabel(it.name, it.baseUrl) },
                selectedIndex = state.providers
                    .indexOfFirst { it.id == provider.id }
                    .coerceAtLeast(0),
                title = "服务商",
                summary = providerLabel(provider.name, provider.baseUrl),
                insideMargin = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                showValue = false,
                onSelectedIndexChange = { index ->
                    state.providers.getOrNull(index)?.id?.let(onSelectProvider)
                },
            )
        }
        SuperDropdown(
            items = provider.models.map { it.id },
            selectedIndex = provider.models.indexOfFirst { it.id == state.effectiveModelId }
                .coerceAtLeast(0),
            title = "模型",
            summary = state.effectiveModelId ?: "未选择模型",
            enabled = provider.models.isNotEmpty(),
            insideMargin = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
            showValue = false,
            onSelectedIndexChange = { index ->
                provider.models.getOrNull(index)?.id?.let(onSelectModel)
            },
        )
        // 本地 Provider 的空列表另有含义（还没下载任何一个模型），由下面的 localModelReady 提示覆盖，
        // 这里只针对在线 Provider 还没拉取过模型的情况。
        if (provider.models.isEmpty() && provider.id != LOCAL_PROVIDER_ID) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "该服务商还没有模型",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(text = "去设置拉取", onClick = onOpenSettings)
            }
        }
        if (provider.id == LOCAL_PROVIDER_ID && !state.localModelReady) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "本地模型还没下载，去设置里下载后即可离线翻译",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(text = "去下载", onClick = onOpenSettings)
            }
        }
    }
}

@Composable
private fun TranslatedImageSection(
    bitmap: Bitmap,
    showingOriginal: Boolean,
    blocks: List<MergedTextBlock>,
    onToggleOriginal: () -> Unit,
    onZoom: () -> Unit,
    onShare: () -> Unit,
    onBlockClick: (MergedTextBlock) -> Unit,
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val aspect = (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat())
        .coerceIn(0.4f, 3.0f)

    Card(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.image_translate_result_title),
                    style = MiuixTheme.textStyles.title4,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(
                        if (showingOriginal) {
                            R.string.image_translate_show_translated
                        } else {
                            R.string.image_translate_show_original
                        },
                    ),
                    onClick = onToggleOriginal,
                    insideMargin = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                )
                TextButton(
                    text = stringResource(R.string.image_translate_zoom),
                    onClick = onZoom,
                    insideMargin = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                )
                TextButton(
                    text = stringResource(R.string.image_translate_share),
                    onClick = onShare,
                    insideMargin = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            HorizontalDivider()
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.image_translate_result_title),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .heightIn(max = 520.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .onSizeChanged { boxSize = it }
                    .pointerInput(bitmap, blocks, boxSize) {
                        detectTapGestures { tapOffset ->
                            val hit = findHitBlock(tapOffset, boxSize, bitmap.width, bitmap.height, blocks)
                            if (hit != null) {
                                onBlockClick(hit)
                            }
                        }
                    },
            )
            Text(
                text = stringResource(R.string.image_translate_tap_block_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

private fun findHitBlock(
    tap: Offset,
    container: IntSize,
    imgW: Int,
    imgH: Int,
    blocks: List<MergedTextBlock>,
): MergedTextBlock? {
    if (container.width <= 0 || container.height <= 0 || imgW <= 0 || imgH <= 0) return null
    val scale = minOf(container.width.toFloat() / imgW, container.height.toFloat() / imgH)
    val drawnW = imgW * scale
    val drawnH = imgH * scale
    val offsetX = (container.width - drawnW) * 0.5f
    val offsetY = (container.height - drawnH) * 0.5f
    val imgX = (tap.x - offsetX) / scale
    val imgY = (tap.y - offsetY) / scale
    if (imgX < 0f || imgX > imgW || imgY < 0f || imgY > imgH) return null
    return blocks.firstOrNull { block ->
        imgX >= block.left - 8f &&
            imgX <= block.right + 8f &&
            imgY >= block.top - 8f &&
            imgY <= block.bottom + 8f
    }
}

@Composable
private fun BlockDetailDialog(
    block: MergedTextBlock,
    onCopySource: () -> Unit,
    onCopyTranslated: () -> Unit,
    onDismiss: () -> Unit,
) {
    SuperDialog(
        show = true,
        title = stringResource(R.string.image_translate_block_detail_title),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SmallTitle(text = "原文", insideMargin = PaddingValues(0.dp))
            SelectionContainer {
                Text(text = block.sourceText, style = MiuixTheme.textStyles.body2)
            }
            HorizontalDivider()
            SmallTitle(text = "译文", insideMargin = PaddingValues(0.dp))
            SelectionContainer {
                Text(
                    text = block.translatedText.ifBlank { block.sourceText },
                    style = MiuixTheme.textStyles.body1,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    text = "复制原文",
                    onClick = onCopySource,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onCopyTranslated,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("复制译文")
                }
            }
            TextButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ZoomImageDialog(
    bitmap: Bitmap,
    onDismiss: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    SuperDialog(
        show = true,
        title = stringResource(R.string.image_translate_result_title),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 240.dp, max = 480.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = nextScale
                            offset = if (nextScale > 1f) offset + pan else Offset.Zero
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = stringResource(R.string.image_translate_result_title),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
            TextButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ResultSection(output: String, onCopy: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "译文",
                style = MiuixTheme.textStyles.title4,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onCopy) {
                Icon(imageVector = MiuixIcons.Copy, contentDescription = "复制译文")
            }
        }
        HorizontalDivider()
        SelectionContainer {
            Text(text = output, style = MiuixTheme.textStyles.paragraph)
        }
    }
}

@Composable
private fun LanguageDialog(
    show: Boolean,
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    SuperDialog(
        show = show,
        title = "选择目标语言",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 400.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Languages.SUPPORTED.forEach { (code, name) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(code) }
                        .padding(vertical = 12.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = name,
                        style = MiuixTheme.textStyles.body1,
                        color = if (code == current) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = code,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        TextButton(
            text = "关闭",
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun providerLabel(name: String, baseUrl: String): String =
    name.ifBlank { baseUrl.ifBlank { "未命名服务商" } }

private fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText("译文", text))
    Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
}

private fun shareImageUri(context: Context, uri: Uri) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.image_translate_share)))
    }
}
