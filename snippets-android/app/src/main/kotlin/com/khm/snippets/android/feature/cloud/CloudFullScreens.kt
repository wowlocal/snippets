package com.khm.snippets.android.feature.cloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.text
import androidx.compose.ui.sensitiveContent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.ui.components.ButtonLevel
import com.khm.snippets.android.ui.components.CodeField
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.FullScreenDialogScaffold
import com.khm.snippets.android.ui.components.LabeledField
import com.khm.snippets.android.ui.components.ProblemCard
import com.khm.snippets.android.ui.components.QrCard
import com.khm.snippets.android.ui.components.SecretBlock
import com.khm.snippets.android.ui.components.SecretCopyAction
import com.khm.snippets.android.ui.components.SecretLeaveDialog
import com.khm.snippets.android.ui.components.SecretScreen
import com.khm.snippets.android.ui.components.SecretTextInput
import com.khm.snippets.android.ui.components.SnippetsButton
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.WarningBox
import com.khm.snippets.android.ui.components.bringIntoViewWhen
import com.khm.snippets.android.ui.components.rememberClipboardPaste
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.CountdownFormat
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.model.SecretScreenUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import com.khm.snippets.core.cloud.CloudInvitation
import com.khm.snippets.core.cloud.CloudProblem
import kotlinx.coroutines.delay

private const val ACCOUNT_KEY_SYMBOLS = 28
private const val KIT_SYMBOLS = 52
private const val KIT_CHECK_SYMBOLS = 8

/** How long an invitation and a sign-in request are good for, for the bar. */
private const val PAIRING_SECONDS = 300L
private const val SIGN_IN_SECONDS = 600L

// region Signing in (§3)

@Composable
internal fun ChooseSignIn(step: CloudOverlay.Choose, isWorking: Boolean, onAnswer: (CloudAnswer) -> Unit) {
    val close = { if (!isWorking) onAnswer(CloudAnswer.Dismiss) }
    FullScreenDialogHost(onDismissRequest = close) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.sync_provider_cloud), onClose = close, compact = compact,
            modifier = Modifier.step(CloudTags.SIGN_IN, "choose"), closeEnabled = !isWorking,
        ) {
            Intro(R.string.cloud_signin_choose_title, R.string.cloud_signin_choose_body)
            step.problem?.let {
                // A new one with each refusal: a screen reader says only what is new.
                key(step.refusals) {
                    Text(
                        text = stringResource(CloudText.signInProblem(it)),
                        modifier = Modifier
                            .padding(top = Spacing.l)
                            .testTag(CloudTags.SIGN_IN_ERROR)
                            .semantics { liveRegion = LiveRegionMode.Assertive },
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Spacer(Modifier.height(Spacing.xl))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                WideButton(
                    if (isWorking) R.string.cloud_signin_creating else R.string.cloud_signin_create, CloudTags.SIGN_IN_CREATE,
                    ButtonLevel.Primary, working = isWorking,
                ) { onAnswer(CloudAnswer.CreateAccount) }
                WideButton(R.string.cloud_signin_use_key, CloudTags.SIGN_IN_USE_KEY, enabled = !isWorking) { onAnswer(CloudAnswer.UseKey) }
                if (step.offersDevice) {
                    WideButton(R.string.cloud_signin_use_device, CloudTags.SIGN_IN_USE_DEVICE, enabled = !isWorking) { onAnswer(CloudAnswer.UseDevice) }
                }
            }
        }
    }
}

/** What is typed lives in this composition and is never saved. */
@Composable
internal fun EnterAccountKey(step: CloudOverlay.EnterKey, isWorking: Boolean, epochSeconds: () -> Long, onAnswer: (CloudAnswer) -> Unit) {
    var symbols by remember { mutableStateOf("") }
    var isShown by remember { mutableStateOf(false) }
    var problem by remember(step) { mutableStateOf(step.problem) }
    val haptics = rememberSnippetsHaptics()
    val wait = step.retryAt?.let { (it - now(epochSeconds)).coerceAtLeast(0) } ?: 0
    val change = { text: String ->
        symbols = CodeFormat.sanitize(text)
        problem = null
    }
    val canSubmit = symbols.isNotEmpty() && !isWorking && wait == 0L
    val submit = { if (canSubmit) onAnswer(CloudAnswer.Text(symbols)) }
    val back = { if (!isWorking) onAnswer(CloudAnswer.Back) }
    LaunchedEffect(step) { if (step.problem != null) haptics.perform(SnippetsHaptic.ValidationFailed) }
    SecureWindowEffect(active = symbols.isNotEmpty())
    FullScreenDialogHost(onDismissRequest = back, secure = symbols.isNotEmpty()) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.sync_provider_cloud), onClose = back, compact = compact,
            modifier = Modifier.step(CloudTags.SIGN_IN, "key"),
            leading = { BackArrow(back, enabled = !isWorking) },
            bottomBar = {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    SnippetsButton(
                        stringResource(R.string.action_back), back, Modifier.testTag(CloudTags.SIGN_IN_BACK), ButtonLevel.Tertiary, enabled = !isWorking,
                    )
                    SnippetsButton(
                        label = stringResource(if (isWorking) R.string.cloud_signin_submitting else R.string.cloud_signin_submit), onClick = submit,
                        modifier = Modifier.testTag(CloudTags.SIGN_IN_SUBMIT), enabled = isWorking || canSubmit, working = isWorking,
                    )
                }
            },
        ) {
            Intro(R.string.cloud_signin_use_key, R.string.cloud_signin_key_body)
            Spacer(Modifier.height(Spacing.xl))
            CodeField(
                value = symbols, onValueChange = change, caption = stringResource(R.string.cloud_signin_key_caption),
                expectedLength = ACCOUNT_KEY_SYMBOLS, onPasteClick = rememberClipboardPaste(change),
                modifier = Modifier.bringIntoViewWhen(problem), tag = CloudTags.SIGN_IN_KEY_FIELD,
                placeholder = stringResource(R.string.cloud_kit_entry_placeholder),
                errorText = problem?.let { stringResource(CloudText.signInProblem(it)) },
                enabled = !isWorking, keyboardActions = KeyboardActions(onDone = { submit() }), isHidden = !isShown,
                leadingAction = {
                    SnippetsIconButton(
                        icon = if (isShown) SnippetsIcon.VisibilityOff else SnippetsIcon.Visibility,
                        contentDescription = stringResource(if (isShown) R.string.cloud_signin_key_hide else R.string.cloud_signin_key_show),
                        onClick = { isShown = !isShown }, tag = CloudTags.SIGN_IN_KEY_VISIBILITY,
                    )
                },
            )
            if (wait > 0) RetryLine(wait)
        }
    }
}

/** Counts down for the eye; a screen reader hears it once. */
@Composable
private fun RetryLine(seconds: Long) {
    val first = remember { seconds }
    val announced = pluralStringResource(R.plurals.cloud_signin_retry, first.toInt(), first.toInt())
    Text(
        text = pluralStringResource(R.plurals.cloud_signin_retry, seconds.toInt(), seconds.toInt()),
        modifier = Modifier
            .padding(top = Spacing.s)
            .clearAndSetSemantics {
                testTag = CloudTags.SIGN_IN_RATE_LIMIT
                contentDescription = announced
                liveRegion = LiveRegionMode.Polite
            },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** The only way on is to say that it is saved. */
@Composable
internal fun SaveAccountKey(step: CloudOverlay.SaveKey, onCopy: (String) -> Unit, onAnswer: (CloudAnswer) -> Unit) {
    var isLeaving by rememberSaveable { mutableStateOf(false) }
    val done = {
        isLeaving = false
        onAnswer(CloudAnswer.Confirm)
    }
    AccountKeyScreen(
        routeTag = CloudTags.SIGN_IN, title = R.string.sync_provider_cloud, heading = R.string.cloud_save_key_title, body = R.string.cloud_save_key_body,
        done = R.string.cloud_save_key_done, key = step.key.displayForm, canClose = false, onCopy = onCopy, onDone = done, onBack = { isLeaving = true },
    )
    if (isLeaving) {
        SecretLeaveDialog(
            message = stringResource(R.string.cloud_save_key_leave), leaveLabel = stringResource(R.string.cloud_save_key_done),
            onGoBack = { isLeaving = false }, onLeave = done,
        )
    }
}

/**
 * CLOUD-KEY-REVEAL (§10.3): the same key can be shown again, so it closes without a question. One
 * that was never saved can be said to be saved here.
 */
@Composable
internal fun ShowAccountKey(step: CloudOverlay.ShowKey, onCopy: (String) -> Unit, onAnswer: (CloudAnswer) -> Unit) {
    val close = { onAnswer(CloudAnswer.Dismiss) }
    AccountKeyScreen(
        routeTag = CloudTags.ACCOUNT_KEY, title = R.string.cloud_key_title, heading = R.string.cloud_key_heading, body = R.string.cloud_key_body,
        done = if (step.isUnsaved) R.string.cloud_save_key_done else R.string.cloud_key_done, key = step.key.displayForm, canClose = true,
        onCopy = onCopy, onDone = if (step.isUnsaved) ({ onAnswer(CloudAnswer.Confirm) }) else close, onBack = close,
    )
}

@Composable
private fun AccountKeyScreen(
    routeTag: String,
    title: Int,
    heading: Int,
    body: Int,
    done: Int,
    key: String,
    canClose: Boolean,
    onCopy: (String) -> Unit,
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    var isCopied by remember(key) { mutableStateOf(false) }
    val haptics = rememberSnippetsHaptics()
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = onBack, secure = true) { compact ->
        SecretScreen(
            ui = SecretScreenUi(
                routeTag = routeTag, title = stringResource(title), heading = stringResource(heading), body = stringResource(body),
                code = CodeFormat.sanitize(key), doneTitle = stringResource(done),
                copiedMessage = if (isCopied) stringResource(R.string.cloud_copied) else null,
                canClose = canClose, closeDescription = stringResource(R.string.action_close), isHidden = isHiddenNow(),
            ),
            onCopy = {
                onCopy(key)
                isCopied = true
                haptics.perform(SnippetsHaptic.SecretCopied)
            },
            onDone = onDone, onClose = onBack, compact = compact,
        )
    }
}

@Composable
internal fun SignInRequest(step: CloudOverlay.SignInRequest, epochSeconds: () -> Long, onCopy: (String) -> Unit, onAnswer: (CloudAnswer) -> Unit) {
    val back = { onAnswer(CloudAnswer.Back) }
    RequestScreen(
        tag = CloudTags.SIGN_IN, title = R.string.sync_provider_cloud, heading = R.string.cloud_signin_use_device, body = R.string.cloud_device_body,
        invitation = step.invitation, totalSeconds = SIGN_IN_SECONDS, epochSeconds = epochSeconds,
        qr = R.string.cloud_device_qr to CloudTags.SIGN_IN_QR, code = R.string.cloud_device_code to CloudTags.SIGN_IN_CODE,
        countdownTag = CloudTags.SIGN_IN_COUNTDOWN, copyTag = CloudTags.SIGN_IN_COPY, onCopy = onCopy, onBack = back,
        leading = { BackArrow(back) },
        ended = step.end?.let { end ->
            {
                val usesKey = end == CloudRequestEnd.Unsupported
                Ended(
                    CloudText.requestEnd(end), CloudTags.SIGN_IN_ERROR,
                    if (usesKey) R.string.cloud_signin_use_key else R.string.cloud_device_restart,
                    if (usesKey) CloudTags.SIGN_IN_USE_KEY else CloudTags.SIGN_IN_RESTART,
                ) { onAnswer(if (usesKey) CloudAnswer.UseKey else CloudAnswer.StartAgain) }
            }
        },
        bottomEnd = { SnippetsButton(stringResource(R.string.action_back), back, Modifier.testTag(CloudTags.SIGN_IN_BACK), ButtonLevel.Tertiary) },
    )
}

// endregion
// region Asking another device (§5)

@Composable
internal fun PairingScreen(step: CloudOverlay.Pairing, epochSeconds: () -> Long, onCopy: (String) -> Unit, onAnswer: (CloudAnswer) -> Unit) {
    val cancel = { onAnswer(CloudAnswer.Back) }
    RequestScreen(
        tag = CloudTags.PAIR, title = R.string.cloud_pair_title, heading = null, body = R.string.cloud_pair_body,
        invitation = step.invitation, totalSeconds = PAIRING_SECONDS, epochSeconds = epochSeconds,
        qr = R.string.cloud_pair_qr to CloudTags.PAIR_QR, code = R.string.cloud_pair_code to CloudTags.PAIR_CODE,
        countdownTag = CloudTags.PAIR_COUNTDOWN, copyTag = CloudTags.PAIR_COPY, onCopy = onCopy, onBack = cancel,
        topAction = { SnippetsButton(stringResource(R.string.cloud_pair_cancel), cancel, Modifier.testTag(CloudTags.PAIR_CANCEL), ButtonLevel.Tertiary) },
        ended = if (step.isExpired) {
            {
                Ended(R.string.cloud_pair_expired, CloudTags.PAIR_EXPIRED, R.string.cloud_pair_new, CloudTags.PAIR_NEW) { onAnswer(CloudAnswer.StartAgain) }
            }
        } else {
            null
        },
        note = if (step.hasPollError) R.string.cloud_pair_poll_error else null,
        bottomEnd = if (step.isExpired) {
            null
        } else {
            {
                SnippetsButton(
                    label = stringResource(R.string.cloud_pair_check), onClick = { onAnswer(CloudAnswer.CheckNow) },
                    modifier = Modifier.testTag(CloudTags.PAIR_CHECK), level = ButtonLevel.Secondary,
                    enabled = step.invitation != null, working = step.isChecking,
                )
            }
        },
    )
}

/**
 * A QR code for another device, the code to compare, and the time that is left. In a wide window
 * the code stands to the left of the instructions.
 *
 * @param invitation Null while it is being made.
 * @param ended In place of the QR code when it can no longer be used.
 */
@Composable
private fun RequestScreen(
    tag: String,
    title: Int,
    heading: Int?,
    body: Int,
    invitation: CloudInvitation?,
    totalSeconds: Long,
    epochSeconds: () -> Long,
    qr: Pair<Int, String>,
    code: Pair<Int, String>,
    countdownTag: String,
    copyTag: String,
    onCopy: (String) -> Unit,
    onBack: () -> Unit,
    ended: (@Composable () -> Unit)?,
    bottomEnd: (@Composable () -> Unit)?,
    leading: (@Composable () -> Unit)? = null,
    topAction: (@Composable () -> Unit)? = null,
    note: Int? = null,
) {
    var isCopied by remember(invitation) { mutableStateOf(false) }
    val haptics = rememberSnippetsHaptics()
    val isHidden = isHiddenNow()
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = onBack, secure = true) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(title), onClose = onBack, compact = compact, modifier = Modifier.step(tag, "device"),
            showClose = false, leading = leading, topAction = topAction,
            bottomBar = {
                BottomRow {
                    if (invitation != null && ended == null && !isHidden) {
                        SnippetsButton(
                            label = stringResource(R.string.cloud_device_copy),
                            onClick = {
                                onCopy(invitation.payload)
                                isCopied = true
                                haptics.perform(SnippetsHaptic.SecretCopied)
                            },
                            modifier = Modifier.testTag(copyTag), level = ButtonLevel.Secondary, icon = SnippetsIcon.ContentCopy,
                        )
                    } else {
                        Spacer(Modifier)
                    }
                    bottomEnd?.invoke()
                }
            },
        ) {
            if (isHidden) return@FullScreenDialogScaffold Hidden()
            val code: @Composable ColumnScope.() -> Unit = {
                when {
                    ended != null -> ended()
                    invitation == null -> Waiting()
                    else -> {
                        QrCard(invitation.payload, stringResource(qr.first), Modifier.testTag(qr.second))
                        Spacer(Modifier.height(Spacing.l))
                        CodeLine(code.first, invitation.confirmationCode, code.second)
                        Spacer(Modifier.height(Spacing.m))
                        TimeLeft(invitation.expiresAtEpochSeconds - now(epochSeconds), totalSeconds, countdownTag)
                        if (isCopied) {
                            Text(
                                text = stringResource(R.string.cloud_device_copied),
                                modifier = Modifier
                                    .padding(top = Spacing.s)
                                    .testTag(TestTags.SECRET_COPIED)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            if (compact) {
                Intro(heading, body)
                Spacer(Modifier.height(Spacing.l))
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = code)
                note?.let { PollNote(it) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xl)) {
                    Column(Modifier.width(Dimens.qrCard), horizontalAlignment = Alignment.CenterHorizontally, content = code)
                    Column(Modifier.weight(1f)) {
                        Intro(heading, body)
                        note?.let { PollNote(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PollNote(text: Int) = Row(
    modifier = Modifier
        .padding(top = Spacing.l)
        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
        .testTag(CloudTags.PAIR_POLL_ERROR),
) {
    val warning = SnippetsTheme.colors.warning
    Glyph(SnippetsIcon.Warning, contentDescription = null, tint = warning)
    Text(stringResource(text), Modifier.padding(start = Spacing.s), color = warning, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Ended(text: Int, tag: String, button: Int, buttonTag: String, onClick: () -> Unit) = Column(
    modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl),
    verticalArrangement = Arrangement.spacedBy(Spacing.l),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(
        text = stringResource(text),
        modifier = Modifier
            .testTag(tag)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
    )
    SnippetsButton(stringResource(button), onClick, Modifier.testTag(buttonTag))
}

@Composable
private fun Waiting() = Box(Modifier.widthIn(max = Dimens.qrCard).fillMaxWidth().aspectRatio(1f), Alignment.Center) { CircularProgressIndicator() }

/** The code is spelled out for a screen reader, and never breaks at its hyphen. */
@Composable
private fun CodeLine(label: Int, code: String, tag: String) {
    val sentence = stringResource(label, code)
    val spoken = stringResource(label, code.split(CodeFormat.SEPARATOR).joinToString(", ") { it.toList().joinToString(" ") })
    val codeStyle = SnippetsTheme.typography.monoCodeLarge
    Text(
        text = buildAnnotatedString {
            append(sentence.replace(code, code.replace("-", "-$WORD_JOINER")))
            val start = sentence.indexOf(code)
            if (start >= 0) addStyle(codeStyle.toSpanStyle(), start, start + code.length + 1)
        },
        modifier = Modifier
            .fillMaxWidth()
            .sensitiveContent()
            .clearAndSetSemantics {
                testTag = tag
                contentDescription = spoken
                text = AnnotatedString(sentence)
            },
        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = codeStyle.lineHeight), textAlign = TextAlign.Center,
    )
}

private const val WORD_JOINER = '\u2060'

@Composable
private fun TimeLeft(seconds: Long, total: Long, tag: String) = Column(Modifier.fillMaxWidth()) {
    val left = seconds.coerceAtLeast(0) * 1_000
    Row(Modifier.testTag(tag).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        Glyph(SnippetsIcon.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = Dimens.iconSmall)
        Text(
            text = stringResource(R.string.cloud_waiting, CountdownFormat.remaining(left).padStart(MINUTES_AND_SECONDS, '0')),
            modifier = Modifier.padding(start = Spacing.s), style = MaterialTheme.typography.bodyMedium,
        )
    }
    LinearProgressIndicator(
        progress = { CountdownFormat.fraction(left, total * 1_000) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.s)
            .clearAndSetSemantics { },
    )
}

private const val MINUTES_AND_SECONDS = 5

// endregion
// region The recovery kit (§6, §9)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnterKit(
    step: CloudOverlay.EnterKit,
    card: CloudCardUi?,
    isWorking: Boolean,
    canScan: Boolean,
    onCopyCode: (String) -> Unit,
    onAnswer: (CloudAnswer) -> Unit,
) {
    var symbols by remember { mutableStateOf("") }
    var isShown by remember { mutableStateOf(false) }
    val isComplete = symbols.length == KIT_SYMBOLS
    val change = { text: String -> symbols = CodeFormat.sanitize(text) }
    val submit = { if (isComplete && !isWorking) onAnswer(CloudAnswer.Text(symbols)) }
    val close = { if (!isWorking) onAnswer(CloudAnswer.Dismiss) }
    val haptics = rememberSnippetsHaptics()
    LaunchedEffect(step.refusals) { if (card != null) haptics.perform(SnippetsHaptic.ValidationFailed) }
    SecureWindowEffect(active = symbols.isNotEmpty())
    FullScreenDialogHost(onDismissRequest = close, secure = symbols.isNotEmpty()) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.cloud_kit_entry_title), onClose = close, compact = compact,
            modifier = Modifier.testTag(CloudTags.KIT_ENTRY), closeEnabled = !isWorking,
            bottomBar = {
                WideButton(R.string.cloud_kit_entry_submit, CloudTags.KIT_ENTRY_SUBMIT, ButtonLevel.Primary, isWorking || isComplete, isWorking, submit)
            },
        ) {
            Intro(null, R.string.cloud_kit_entry_body)
            Spacer(Modifier.height(Spacing.xl))
            CodeField(
                value = symbols, onValueChange = change, caption = stringResource(R.string.cloud_kit_code_caption),
                expectedLength = KIT_SYMBOLS, onPasteClick = null, tag = CloudTags.KIT_ENTRY_FIELD,
                placeholder = stringResource(R.string.cloud_kit_entry_placeholder), enabled = !isWorking,
                keyboardActions = KeyboardActions(onDone = { submit() }), isHidden = !isShown,
            )
            Text(
                text = if (isComplete) stringResource(R.string.cloud_kit_entry_complete) else stringResource(R.string.cloud_kit_entry_incomplete, symbols.length, KIT_SYMBOLS),
                modifier = Modifier.padding(start = Spacing.l, top = Spacing.xs).testTag(CloudTags.KIT_ENTRY_PROGRESS),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                TextAction(R.string.action_paste, CloudTags.KIT_ENTRY_PASTE, !isWorking, rememberClipboardPaste(change))
                TextAction(if (isShown) R.string.cloud_kit_entry_hide else R.string.cloud_kit_entry_show, CloudTags.KIT_ENTRY_VISIBILITY) { isShown = !isShown }
                if (canScan) TextAction(R.string.cloud_unlock_scan, CloudTags.KIT_ENTRY_SCAN, !isWorking) { onAnswer(CloudAnswer.Scan) }
            }
            if (card != null) {
                val modifier = Modifier.bringIntoViewWhen(card).padding(top = Spacing.m)
                key(step.refusals) {
                    ProblemCard(
                        problem = ProblemUi(card.code, card.title.resolve(), card.message.resolve(), card.severity), tagArea = CloudTags.AREA,
                        onCopyCode = { onCopyCode(card.code) }, modifier = modifier,
                    )
                }
            }
        }
    }
    if (step.hasNoCamera) NoCameraDialog(isForKit = true, onAnswer)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShowKit(step: CloudOverlay.ShowKit, onCopy: (String) -> Unit, onShare: (String) -> Unit, onAnswer: (CloudAnswer) -> Unit) {
    var isCopied by remember(step) { mutableStateOf(false) }
    val haptics = rememberSnippetsHaptics()
    val isHidden = isHiddenNow()
    val later = { onAnswer(CloudAnswer.Back) }
    val sharedText = kitText(step.kit, stringResource(R.string.cloud_kit_share_title), stringResource(R.string.cloud_kit_share_note))
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = later, secure = true) { compact ->
        KitScaffold("save", compact, later, bottomBar = {
            if (!isHidden) WideButton(R.string.cloud_kit_verify, TestTags.SECRET_DONE, ButtonLevel.Primary) { onAnswer(CloudAnswer.Confirm) }
        }) {
            if (isHidden) return@KitScaffold Hidden()
            Intro(null, R.string.cloud_kit_body)
            Spacer(Modifier.height(Spacing.l))
            QrCard(step.kit.payload, stringResource(R.string.cloud_kit_qr), Modifier.align(Alignment.CenterHorizontally).testTag(CloudTags.KIT_QR))
            Spacer(Modifier.height(Spacing.l))
            Text(
                stringResource(R.string.cloud_kit_code_caption), Modifier.padding(bottom = Dimens.fieldCaptionGap),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
            )
            SecretBlock(CodeFormat.sanitize(step.kit.code))
            Spacer(Modifier.height(Spacing.m))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                SecretCopyAction(
                    label = stringResource(R.string.cloud_kit_copy),
                    onCopy = {
                        onCopy(step.kit.code)
                        isCopied = true
                        haptics.perform(SnippetsHaptic.SecretCopied)
                    },
                    copiedMessage = if (isCopied) stringResource(R.string.cloud_copied) else null,
                )
                SnippetsButton(
                    stringResource(R.string.cloud_kit_share), { onShare(sharedText) }, Modifier.testTag(CloudTags.KIT_SHARE), ButtonLevel.Tertiary, SnippetsIcon.Share,
                )
            }
            Spacer(Modifier.height(Spacing.l))
            WarningBox(stringResource(R.string.cloud_kit_warning), CloudTags.KIT + TestTags.SECRET_WARNING_SUFFIX)
        }
    }
}

@Composable
internal fun CheckKit(step: CloudOverlay.CheckKit, isWorking: Boolean, onAnswer: (CloudAnswer) -> Unit) {
    var symbols by remember { mutableStateOf("") }
    var hasMismatch by remember(step) { mutableStateOf(step.mismatches > 0) }
    val showAgain = { if (!isWorking) onAnswer(CloudAnswer.Back) }
    val canSubmit = symbols.length == KIT_CHECK_SYMBOLS && !isWorking
    val submit = { if (canSubmit) onAnswer(CloudAnswer.Text(symbols)) }
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = showAgain, secure = true) { compact ->
        KitScaffold("check", compact, onLater = { if (!isWorking) onAnswer(CloudAnswer.Dismiss) }, bottomBar = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                WideButton(R.string.cloud_kit_check_submit, CloudTags.KIT_CHECK_SUBMIT, ButtonLevel.Primary, isWorking || canSubmit, isWorking, submit)
                WideButton(R.string.cloud_kit_show_again, CloudTags.KIT_SHOW_AGAIN, ButtonLevel.Tertiary, !isWorking, onClick = showAgain)
            }
        }) {
            Intro(null, R.string.cloud_kit_check_body)
            Spacer(Modifier.height(Spacing.xl))
            CodeField(
                value = symbols,
                onValueChange = {
                    symbols = it.take(KIT_CHECK_SYMBOLS)
                    hasMismatch = false
                },
                caption = stringResource(R.string.cloud_kit_check_caption), expectedLength = KIT_CHECK_SYMBOLS, onPasteClick = null,
                tag = CloudTags.KIT_CHECK_FIELD, errorText = if (hasMismatch) stringResource(R.string.cloud_kit_check_error) else null,
                enabled = !isWorking, keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        }
    }
}

/** `Save Later` stands where the close button is elsewhere: closing keeps the kit for another time. */
@Composable
private fun KitScaffold(step: String, compact: Boolean, onLater: () -> Unit, bottomBar: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    FullScreenDialogScaffold(
        title = stringResource(R.string.cloud_kit_title), onClose = onLater, compact = compact, modifier = Modifier.step(CloudTags.KIT, step),
        leading = { SnippetsButton(stringResource(R.string.cloud_kit_later), onLater, Modifier.testTag(CloudTags.KIT_LATER), ButtonLevel.Tertiary) },
        bottomBar = bottomBar, content = content,
    )

// endregion

/** `cloud/paste` (§7). */
@Composable
internal fun PasteInvitation(onAnswer: (CloudAnswer) -> Unit) {
    var text by remember { mutableStateOf("") }
    val close = { onAnswer(CloudAnswer.Dismiss) }
    val change = { new: String -> text = new }
    SecureWindowEffect(active = text.isNotEmpty())
    FullScreenDialogHost(onDismissRequest = close, secure = text.isNotEmpty()) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.cloud_paste_title), onClose = close, compact = compact, modifier = Modifier.testTag(CloudTags.PASTE),
            bottomBar = {
                WideButton(R.string.cloud_paste_submit, CloudTags.PASTE_SUBMIT, ButtonLevel.Primary, text.isNotBlank()) { onAnswer(CloudAnswer.Text(text.trim())) }
            },
        ) {
            Intro(null, R.string.cloud_paste_body)
            Spacer(Modifier.height(Spacing.xl))
            SecretTextInput {
                LabeledField(
                    value = text, onValueChange = change, caption = stringResource(R.string.cloud_paste_caption), tag = CloudTags.PASTE_FIELD,
                    singleLine = false, minHeight = Dimens.bodyFieldMinHeight, textStyle = SnippetsTheme.typography.monoField,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, KeyboardType.Password, ImeAction.Default),
                    trailing = {
                        SnippetsIconButton(
                            SnippetsIcon.ContentPaste, stringResource(R.string.action_paste), rememberClipboardPaste(change),
                            tag = CloudTags.PASTE_FIELD + TestTags.Field.PASTE,
                        )
                    },
                )
            }
        }
    }
}

// region Shared pieces

/** The root of a screen with several steps says which one it is. */
private fun Modifier.step(tag: String, step: String): Modifier = testTag(tag).semantics { stateDescription = step }

/** The app is not in front: nothing that is secret is on the screen then. */
@Composable
private fun isHiddenNow(): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
}

@Composable
private fun Hidden() = Text(
    text = stringResource(R.string.secret_hidden),
    modifier = Modifier
        .fillMaxWidth()
        .padding(vertical = Spacing.xxxl)
        .testTag(TestTags.SECRET_HIDDEN),
    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
)

/** The device's clock, read every second while this is on the screen. */
@Composable
private fun now(epochSeconds: () -> Long): Long {
    val now by produceState(epochSeconds()) {
        while (true) {
            delay(1_000)
            value = epochSeconds()
        }
    }
    return now
}

@Composable
private fun Intro(heading: Int?, body: Int) {
    Spacer(Modifier.height(Spacing.s))
    if (heading != null) {
        Text(
            stringResource(heading), Modifier.padding(bottom = Spacing.s).semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
        )
    }
    Text(stringResource(body), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun BackArrow(onBack: () -> Unit, enabled: Boolean = true) =
    SnippetsIconButton(SnippetsIcon.ArrowBack, stringResource(R.string.action_back), onBack, tag = TestTags.TOPBAR_CLOSE, enabled = enabled)

/** Two buttons at the ends of a line, or one under the other in large text. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BottomRow(content: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Arrangement.spacedBy(Spacing.xs)) { content() }

@Composable
private fun WideButton(
    label: Int,
    tag: String,
    level: ButtonLevel = ButtonLevel.Secondary,
    enabled: Boolean = true,
    working: Boolean = false,
    onClick: () -> Unit,
) = SnippetsButton(stringResource(label), onClick, Modifier.fillMaxWidth().testTag(tag), level, enabled = enabled, working = working)

@Composable
private fun TextAction(label: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) =
    SnippetsButton(stringResource(label), onClick, Modifier.testTag(tag), ButtonLevel.Tertiary, enabled = enabled)

// endregion
