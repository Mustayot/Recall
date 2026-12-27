package com.mustayot.recall.ui.library

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.domain.LexemeKind
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.EditIntent
import com.mustayot.recall.ui.common.BodyLine
import com.mustayot.recall.ui.common.Chip
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.common.DetailBlock
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallNoticeTone
import com.mustayot.recall.ui.common.RecallTextField
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.common.labelZh
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.components.WordText
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 词义页（对照原型 `word` + `edit`）：
 *  - 详情态（[SenseEditorMode.DETAIL]）：大词形 / IPA / 发音状态 / 词典编辑式字段 / 暂停 / 听音 / 关联 / 回收站；
 *  - 编辑态（[SenseEditorMode.EDIT]）：新增或编辑表单，保留草稿、校验、未保存退出确认与键盘 Insets。
 */
@Composable
fun SenseEditorScreen(
    container: AppContainer,
    senseId: String?,
    initialDeckId: String?,
    onTabGuardChanged: (((String) -> Boolean)?) -> Unit,
    onDone: (String?) -> Unit,
) {
    val viewModel: SenseEditorViewModel = viewModel(
        key = "sense-${senseId ?: "new"}-${initialDeckId ?: ""}",
        factory = SenseEditorViewModel.factory(container, senseId, initialDeckId),
    )
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current

    // R1-A：手动替换发音音频用 SAF 选本地文件（不申请存储权限）。
    var pendingPronunciationId by rememberSaveable { mutableStateOf<String?>(null) }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pendingPronunciationId
        pendingPronunciationId = null
        if (uri != null && target != null) {
            viewModel.replaceAudio(target) { context.contentResolver.openInputStream(uri) }
        }
    }

    var exitTab by rememberSaveable { mutableStateOf<String?>(null) }
    DisposableEffect(viewModel, onTabGuardChanged) {
        onTabGuardChanged { tab ->
            val current = viewModel.state.value
            when {
                current.saving || current.done -> true
                current.dirty -> {
                    exitTab = tab
                    viewModel.requestBack()
                    true
                }
                else -> false
            }
        }
        onDispose { onTabGuardChanged(null) }
    }

    BackHandler { viewModel.requestBack() }
    LaunchedEffect(state.done) {
        if (state.done) onDone(exitTab)
    }

    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        RecallTopBar(
            title = when {
                state.mode == SenseEditorMode.DETAIL -> "词义详情"
                state.isNew -> "新增词义"
                else -> "编辑词义"
            },
            onBack = viewModel::requestBack,
            actions = {
                if (state.mode == SenseEditorMode.DETAIL && !state.isNew) {
                    TopBarTextAction(text = "编辑", onClick = viewModel::startEdit)
                }
            },
        )
        if (state.loading) {
            LoadingIndicator(text = "正在读取词义…")
            return@Column
        }
        when (state.mode) {
            SenseEditorMode.DETAIL -> SenseDetailBody(
                state = state,
                onTogglePause = viewModel::togglePauseAll,
                onToggleListening = viewModel::toggleListeningCard,
                onToggleDeck = viewModel::toggleDeckNow,
                onRequestTrash = viewModel::requestTrash,
                onEdit = viewModel::startEdit,
                onReplaceAudio = { pronunciationId ->
                    pendingPronunciationId = pronunciationId
                    audioPicker.launch(arrayOf("audio/*"))
                },
                onConsumeAudioMessage = viewModel::consumeAudioMessage,
                onConsumeSavedMessage = viewModel::consumeSavedMessage,
            )

            SenseEditorMode.EDIT -> SenseEditBody(
                state = state,
                onUpdateForm = viewModel::updateForm,
                onToggleDeck = viewModel::toggleDeck,
                onSave = viewModel::save,
                onCancel = viewModel::requestBack,
                onReplaceAudio = { pronunciationId ->
                    pendingPronunciationId = pronunciationId
                    audioPicker.launch(arrayOf("audio/*"))
                },
                onConsumeAudioMessage = viewModel::consumeAudioMessage,
            )
        }
    }

    if (state.showIntentDialog) {
        EditIntentDialog(
            onCorrection = { viewModel.chooseIntent(EditIntent.CORRECTION) },
            onNewSense = { viewModel.chooseIntent(EditIntent.NEW_SENSE) },
            onDismiss = viewModel::dismissIntent,
        )
    }

    if (state.showDiscardDialog) {
        ConfirmDialog(
            title = "放弃这次修改？",
            message = "表单里有还没保存的内容，离开后这些修改会丢失。",
            confirmLabel = "放弃修改",
            onConfirm = viewModel::confirmDiscard,
            onDismiss = {
                exitTab = null
                viewModel.dismissDiscard()
            },
        )
    }

    if (state.pendingTrash) {
        ConfirmDialog(
            title = "移入回收站？",
            message = "词义会进入回收站，可以在那里恢复；正式学习进度与历史不会被删除。",
            confirmLabel = "移入回收站",
            onConfirm = viewModel::confirmTrash,
            onDismiss = viewModel::dismissTrash,
        )
    }
}

// ------------------------------------------------------------------ 详情态

@Composable
private fun SenseDetailBody(
    state: SenseEditorUiState,
    onTogglePause: () -> Unit,
    onToggleListening: () -> Unit,
    onToggleDeck: (String) -> Unit,
    onRequestTrash: () -> Unit,
    onEdit: () -> Unit,
    onReplaceAudio: (String) -> Unit,
    onConsumeAudioMessage: () -> Unit,
    onConsumeSavedMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val form = state.form

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = RecallDimens.pageHorizontal,
            end = RecallDimens.pageHorizontal,
            top = RecallDimens.spacing8,
            bottom = RecallDimens.spacing24,
        ),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        item(key = "head") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
            ) {
                Text(
                    text = "WORD DETAIL",
                    color = colors.onSurfaceSecondary,
                    style = typography.caption.copy(fontWeight = FontWeight.Medium),
                )
                WordText(word = form.word.ifBlank { "（词形缺失）" })
                if (form.ipaUs.isNotBlank()) {
                    Text(text = form.ipaUs, color = colors.onSurfaceSecondary, style = typography.ipa)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                ) {
                    Chip(text = verificationLabel(form.ipaVerification))
                    if (state.cardsKnown) {
                        Chip(text = "${state.cardCount} 张卡片")
                        if (state.pausedAll) Chip(text = "已暂停")
                        if (AudioFeatureGate.pronunciationEnabled) {
                            Chip(text = if (state.audioCardEnabled) "听音已启用" else "听音未启用")
                        }
                    }
                }
            }
        }

        state.error?.let { message ->
            item(key = "error") { NoticePanel(text = message, tone = RecallNoticeTone.DANGER) }
        }
        state.savedMessage?.let { message ->
            item(key = "saved") {
                GroupPanel {
                    GroupRow(title = message, onClick = onConsumeSavedMessage)
                }
            }
        }

        item(key = "sense") {
            GroupPanel {
                Column(
                    modifier = Modifier.padding(RecallDimens.spacing16),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                ) {
                    Text(
                        text = form.pos.labelZh(),
                        color = colors.onSurfaceSecondary,
                        style = typography.caption,
                    )
                    Text(text = form.meaningZh, color = colors.onSurface, style = typography.meaningZh)
                    DetailBlock(label = "英文释义", value = form.definitionEn)
                    DetailBlock(
                        label = "例句",
                        value = listOf(form.exampleEn, form.exampleZh)
                            .filter { it.isNotBlank() }
                            .joinToString("\n"),
                    )
                    DetailBlock(label = "搭配", value = form.collocations)
                    DetailBlock(label = "近义辨析", value = formatSynonymNotes(form.synonymNotes))
                    DetailBlock(label = "反义词", value = form.antonyms)
                    DetailBlock(label = "常见错误", value = form.commonErrors)
                    DetailBlock(label = "语体", value = form.register)
                    DetailBlock(
                        label = "提示（英译中 / 中译英）",
                        value = listOf(form.promptEnToZh, form.promptZhToEn)
                            .filter { it.isNotBlank() }
                            .joinToString("\n"),
                    )
                    if (state.sources.isNotEmpty()) {
                        DetailBlock(
                            label = "来源",
                            value = state.sources.joinToString("\n") { source ->
                                listOfNotNull(source.type, source.url, source.note).joinToString(" · ")
                            },
                        )
                    }
                }
            }
        }

        item(key = "manageHeader") { SectionHeader(title = "学习与词库管理") }
        item(key = "manage") {
            GroupPanel {
                GroupRow(
                    title = if (state.pausedAll) "恢复学习" else "暂停学习",
                    subtitle = "暂停不改变到期时间，也不删除任何数据",
                    onClick = onTogglePause,
                    enabled = state.cardsKnown && state.cardCount > 0,
                )
                if (AudioFeatureGate.pronunciationEnabled) {
                    GroupDivider()
                    GroupRow(
                        title = if (state.audioCardEnabled) "停用听音卡" else "启用听音卡",
                        subtitle = "只影响这个词义的听音方向",
                        onClick = onToggleListening,
                        enabled = state.cardsKnown,
                    )
                }
                GroupDivider()
                GroupRow(
                    title = "编辑词义",
                    subtitle = "保存时可选择「修正」或「作为新词义」",
                    onClick = onEdit,
                )
                GroupDivider()
                GroupRow(
                    title = "移入回收站",
                    subtitle = "可恢复；学习历史不会被删除",
                    onClick = onRequestTrash,
                )
            }
        }

        item(key = "decks") {
            Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                SectionHeader(
                    title = "所属词库",
                    supporting = "可以同时属于多个词库；进度跨词库共享",
                )
                GroupPanel {
                    if (state.decks.isEmpty()) {
                        GroupRow(title = "还没有词库", subtitle = "先到词库页新建一个")
                    } else {
                        state.decks.forEachIndexed { index, deck ->
                            if (index > 0) GroupDivider()
                            val checked = deck.id in state.selectedDeckIds
                            GroupRow(
                                title = deck.name,
                                value = if (checked) "✓ 已关联" else "未关联",
                                onClick = { onToggleDeck(deck.id) },
                                role = Role.Checkbox,
                                enabled = !state.membershipBusy,
                                contentDescription = "${deck.name}${if (checked) "，已关联" else "，未关联"}",
                            )
                        }
                    }
                }
            }
        }

        if (AudioFeatureGate.pronunciationEnabled && state.pronunciations.isNotEmpty()) {
            item(key = "audioHeader") {
                SectionHeader(
                    title = "发音音频",
                    supporting = "手动替换只影响这条读音；旧音频保留为备用绑定，可回退",
                )
            }
            item(key = "audio") {
                AudioPanel(
                    state = state,
                    onReplaceAudio = onReplaceAudio,
                    onConsumeAudioMessage = onConsumeAudioMessage,
                )
            }
        } else if (AudioFeatureGate.pronunciationEnabled) {
            item(key = "audioEmpty") {
                NoticePanel(
                    text = "这个词义还没有读音记录，因此没有可验证的发音。" +
                        "在编辑表单里补上音标并保存后，可以逐条替换并核验发音音频。",
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 编辑态

@Composable
private fun SenseEditBody(
    state: SenseEditorUiState,
    onUpdateForm: ((SenseFormState) -> SenseFormState) -> Unit,
    onToggleDeck: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onReplaceAudio: (String) -> Unit,
    onConsumeAudioMessage: () -> Unit,
) {
    val form = state.form
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                horizontal = RecallDimens.pageHorizontal,
                vertical = RecallDimens.spacing8,
            ),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        PageHead(
            eyebrow = "EDITOR",
            title = if (state.isNew) "新增词义" else "编辑词义",
            subtitle = "词形与中文释义必填；其余字段按需填写。",
        )

        state.error?.let { message ->
            NoticePanel(text = message, tone = RecallNoticeTone.DANGER)
        }

        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
            ) {
                SectionLabel(text = "必填")
                RecallTextField(
                    label = "词形（英文原文）",
                    value = form.word,
                    onValueChange = { value -> onUpdateForm { it.copy(word = value) } },
                    placeholder = "例如 serendipity",
                )
                RecallTextField(
                    label = "中文释义",
                    value = form.meaningZh,
                    onValueChange = { value -> onUpdateForm { it.copy(meaningZh = value) } },
                    placeholder = "例如 意外发现珍奇事物的能力",
                )
                SectionLabel(text = "词性")
                ChoiceRow(
                    options = PartOfSpeech.entries.map { it.labelZh() },
                    selectedIndex = PartOfSpeech.entries.indexOf(form.pos),
                    onSelect = { index -> onUpdateForm { it.copy(pos = PartOfSpeech.entries[index]) } },
                )
                SectionLabel(text = "词形类别")
                ChoiceRow(
                    options = listOf("单词", "短语", "搭配"),
                    selectedIndex = LexemeKind.entries.indexOf(form.kind),
                    onSelect = { index -> onUpdateForm { it.copy(kind = LexemeKind.entries[index]) } },
                )
            }
        }

        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
            ) {
                SectionLabel(text = "释义与例句")
                RecallTextField(
                    label = "英文释义",
                    value = form.definitionEn,
                    onValueChange = { value -> onUpdateForm { it.copy(definitionEn = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "例句（英文）",
                    value = form.exampleEn,
                    onValueChange = { value -> onUpdateForm { it.copy(exampleEn = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "例句译文（中文）",
                    value = form.exampleZh,
                    onValueChange = { value -> onUpdateForm { it.copy(exampleZh = value) } },
                    singleLine = false,
                    minLines = 2,
                )
            }
        }

        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
            ) {
                SectionLabel(text = "用法细节")
                RecallTextField(
                    label = "搭配（每行一条）",
                    value = form.collocations,
                    onValueChange = { value -> onUpdateForm { it.copy(collocations = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "近义辨析（每行「词 | 区别」）",
                    value = form.synonymNotes,
                    onValueChange = { value -> onUpdateForm { it.copy(synonymNotes = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "反义词（每行一条）",
                    value = form.antonyms,
                    onValueChange = { value -> onUpdateForm { it.copy(antonyms = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "常见错误（每行一条）",
                    value = form.commonErrors,
                    onValueChange = { value -> onUpdateForm { it.copy(commonErrors = value) } },
                    singleLine = false,
                    minLines = 2,
                )
                RecallTextField(
                    label = "语体",
                    value = form.register,
                    onValueChange = { value -> onUpdateForm { it.copy(register = value) } },
                    placeholder = "例如 书面 / 口语 / 正式",
                )
            }
        }

        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
            ) {
                SectionLabel(text = if (AudioFeatureGate.pronunciationEnabled) "发音与提示" else "音标与提示")
                RecallTextField(
                    label = "音标（美式 IPA）",
                    value = form.ipaUs,
                    onValueChange = { value -> onUpdateForm { it.copy(ipaUs = value) } },
                    placeholder = "/ˌserənˈdɪpəti/",
                )
                SectionLabel(text = "音标核验状态")
                ChoiceRow(
                    options = VerificationStatus.entries.map { verificationLabel(it) },
                    selectedIndex = VerificationStatus.entries.indexOf(form.ipaVerification),
                    onSelect = { index ->
                        onUpdateForm { it.copy(ipaVerification = VerificationStatus.entries[index]) }
                    },
                )
                NoticePanel(text = "自己填写的音标默认算「未核验」，学习卡上会如实标注，不会自动变成已核验。")
                RecallTextField(
                    label = "英译中提示（可选，不泄露答案）",
                    value = form.promptEnToZh,
                    onValueChange = { value -> onUpdateForm { it.copy(promptEnToZh = value) } },
                )
                RecallTextField(
                    label = "中译英提示 / 同义词提示（可选）",
                    value = form.promptZhToEn,
                    onValueChange = { value -> onUpdateForm { it.copy(promptZhToEn = value) } },
                )
            }
        }

        if (state.sources.isNotEmpty()) {
            GroupPanel {
                Column(
                    modifier = Modifier.padding(RecallDimens.spacing16),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                ) {
                    SectionHeader(title = "来源", supporting = "这些来源随词义保留，界面不可编辑")
                    state.sources.forEach { source ->
                        BodyLine(
                            text = listOfNotNull(source.type, source.url, source.note).joinToString(" · "),
                        )
                    }
                }
            }
        }

        GroupPanel {
            Column(modifier = Modifier.padding(RecallDimens.spacing16)) {
                SectionHeader(title = "所属词库", supporting = "可以同时属于多个词库；进度跨词库共享")
                if (state.decks.isEmpty()) {
                    NoticePanel(text = "还没有词库，先到词库页新建一个。")
                }
                state.decks.forEach { deck ->
                    val checked = deck.id in state.selectedDeckIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = RecallDimens.minTouchTarget)
                            .toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { onToggleDeck(deck.id) },
                            )
                            .semantics { contentDescription = "${deck.name}${if (checked) "，已选中" else ""}" },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
                    ) {
                        Text(
                            text = if (checked) "✓" else "○",
                            color = if (checked) LocalRecallColors.current.accent else LocalRecallColors.current.onSurfaceSecondary,
                            style = LocalRecallTypographyTokens.current.body,
                        )
                        BodyLine(text = deck.name)
                    }
                }
            }
        }

        if (AudioFeatureGate.pronunciationEnabled && !state.isNew && state.pronunciations.isNotEmpty()) {
            AudioPanel(
                state = state,
                onReplaceAudio = onReplaceAudio,
                onConsumeAudioMessage = onConsumeAudioMessage,
            )
        }

        PrimaryButton(
            text = if (state.saving) "保存中…" else "保存词义",
            onClick = onSave,
            enabled = !state.saving,
            fillWidth = true,
        )
        SecondaryButton(text = "放弃", onClick = onCancel, enabled = !state.saving, fillWidth = true)
        if (!state.isNew) {
            NoticePanel(text = "保存时会先问你：这次是「修正」（保留学习进度）还是「作为新词义」（不继承进度）。")
        }
    }
}

// ------------------------------------------------------------------ 发音音频面板

@Composable
private fun AudioPanel(
    state: SenseEditorUiState,
    onReplaceAudio: (String) -> Unit,
    onConsumeAudioMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    GroupPanel {
        Column(
            modifier = Modifier.padding(RecallDimens.spacing16),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        ) {
            SectionHeader(
                title = "发音音频",
                supporting = "手动替换只影响这条读音；旧音频保留为备用绑定，可回退",
            )
            state.pronunciations.forEach { pronunciation ->
                Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                    SectionLabel(
                        text = buildString {
                            append("读音 ")
                            append(pronunciation.ipaUs)
                            pronunciation.spokenForm?.takeIf { it.isNotBlank() }?.let {
                                append(" · 朗读词形 ").append(it)
                            }
                        },
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Chip(
                            text = if (pronunciation.readingConfirmed) {
                                "读音已由来源确认"
                            } else {
                                "读音未经来源确认"
                            },
                            tone = if (pronunciation.readingConfirmed) {
                                com.mustayot.recall.ui.common.RecallChipTone.NEUTRAL
                            } else {
                                com.mustayot.recall.ui.common.RecallChipTone.DANGER
                            },
                        )
                        Chip(text = "${pronunciation.assets.size} 条音频")
                    }
                    if (pronunciation.assets.isEmpty()) {
                        NoticePanel(text = "还没有音频。可以用下面的按钮选一个本地音频文件替换。")
                    }
                    pronunciation.assets.forEach { asset ->
                        Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                            DetailBlock(
                                label = "来源 / 许可",
                                value = "来源页：${asset.sourcePage ?: "未提供"}\n" +
                                    "作者：${asset.author ?: "未提供"}\n" +
                                    "许可证：${asset.license ?: "未声明"}",
                            )
                            DetailBlock(
                                label = "实测状态",
                                value = "格式与可解码性：${if (asset.formatVerified) "已实测通过" else "未实测"}\n" +
                                    "口音：${asset.accent ?: "未知"}\n" +
                                    "记录来源：${if (asset.cacheOrigin == "downloaded") "在线下载缓存" else "导入/本地文件"}",
                            )
                            DetailBlock(
                                label = "审听状态",
                                value = if (asset.humanAudited) {
                                    "人工审听：已由人实际听过确认"
                                } else {
                                    "人工审听：未人工审听（自动校验不等于人工审听）"
                                },
                            )
                            if (!asset.isDefault) {
                                Chip(text = "备用绑定（当前不是默认）")
                            }
                        }
                    }
                    SecondaryButton(
                        text = if (state.audioBusy) "替换中…" else "替换发音音频",
                        onClick = { onReplaceAudio(pronunciation.pronunciationId) },
                        enabled = !state.audioBusy,
                        fillWidth = true,
                    )
                }
            }
            state.audioMessage?.let { message ->
                Text(
                    text = message,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = RecallDimens.minTouchTarget)
                        .clickable(role = Role.Button) { onConsumeAudioMessage() },
                    color = colors.onSurface,
                    style = typography.caption,
                )
            }
            NoticePanel(
                text = "替换会实测容器/编码与可解码性，不通过的文件不会入库；" +
                    "口音按美式声明，旧音频不会被删除，人工审听状态也不会被自动置位。",
            )
        }
    }
}

// ------------------------------------------------------------------ 辅助

/** 音标核验状态的中文文案。 */
private fun verificationLabel(status: VerificationStatus): String = when (status) {
    VerificationStatus.UNVERIFIED -> "音标未核验"
    VerificationStatus.SOURCE_CHECKED -> "已核对来源"
    VerificationStatus.AUDIO_AUDITED -> "已审听录音"
}

/** 「词 | 区别」逐行显示成「词 —— 区别」，空区别只显示词。 */
private fun formatSynonymNotes(text: String): String = text.lines()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .joinToString("\n") { line ->
        val parts = line.split("|", limit = 2)
        if (parts.size == 2 && parts[1].isNotBlank()) {
            "${parts[0].trim()} —— ${parts[1].trim()}"
        } else {
            parts[0].trim()
        }
    }

/** 编辑意图选择：修正（保留进度）或作为新词义（不继承进度）。 */
@Composable
private fun EditIntentDialog(
    onCorrection: () -> Unit,
    onNewSense: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.onSurface,
        title = { Text(text = "这次修改怎么算？", style = typography.body.copy(fontWeight = FontWeight.SemiBold)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12)) {
                Text(
                    text = "修正：只改拼写、例句、音标等，测试目标不变，保留已有学习进度。",
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                )
                Text(
                    text = "作为新词义：释义或测试目标发生了实质变化，会创建一个新词义，不继承旧的进度。",
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                androidx.compose.material3.TextButton(onClick = onCorrection) {
                    Text(text = "修正（保留进度）", color = colors.accent, style = typography.body)
                }
                androidx.compose.material3.TextButton(onClick = onNewSense) {
                    Text(text = "作为新词义", color = colors.accent, style = typography.body)
                }
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(text = "取消", color = colors.onSurfaceSecondary, style = typography.body)
            }
        },
    )
}

/** 轻量选择行：横向滚动的文字选项，选中项用品牌容器色底。 */
@Composable
private fun ChoiceRow(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Text(
                text = label,
                modifier = Modifier
                    .heightIn(min = RecallDimens.minTouchTarget)
                    .background(
                        color = if (selected) colors.brandContainer else colors.surface,
                        shape = RoundedCornerShape(RecallDimens.buttonRadius),
                    )
                    .clickable(role = Role.RadioButton) { onSelect(index) }
                    .padding(horizontal = RecallDimens.spacing12, vertical = RecallDimens.spacing12)
                    .semantics { contentDescription = "$label${if (selected) "，已选中" else ""}" },
                color = if (selected) colors.accent else colors.onSurface,
                style = typography.caption,
                maxLines = 1,
            )
        }
    }
}
