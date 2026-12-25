package com.khm.snippets.android.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import com.khm.snippets.android.R
import com.khm.snippets.android.ui.theme.Dimens

/**
 * The Material Symbols used by the app (DESIGN.md §8): Outlined, weight 400, grade 0, optical
 * size 24, bundled as vector drawables named `ic_<symbol>`. The filled variant exists only for
 * the on-state of a toggle.
 */
enum class SnippetsIcon(@param:DrawableRes val resId: Int) {
    Add(R.drawable.ic_add),
    ArrowBack(R.drawable.ic_arrow_back),
    Check(R.drawable.ic_check),
    Close(R.drawable.ic_close),
    Cloud(R.drawable.ic_cloud),
    CloudDone(R.drawable.ic_cloud_done),
    CloudDownload(R.drawable.ic_cloud_download),
    CloudOff(R.drawable.ic_cloud_off),
    Commit(R.drawable.ic_commit),
    ContentCopy(R.drawable.ic_content_copy),
    ContentPaste(R.drawable.ic_content_paste),
    Delete(R.drawable.ic_delete),
    Description(R.drawable.ic_description),
    Devices(R.drawable.ic_devices),
    Edit(R.drawable.ic_edit),
    EnhancedEncryption(R.drawable.ic_enhanced_encryption),
    Error(R.drawable.ic_error),
    ExpandLess(R.drawable.ic_expand_less),
    ExpandMore(R.drawable.ic_expand_more),
    FileCopy(R.drawable.ic_file_copy),
    FileOpen(R.drawable.ic_file_open),
    FileSave(R.drawable.ic_file_save),
    FilterList(R.drawable.ic_filter_list),
    HardDrive(R.drawable.ic_hard_drive),
    Info(R.drawable.ic_info),
    Key(R.drawable.ic_key),
    Keyboard(R.drawable.ic_keyboard),
    Label(R.drawable.ic_label),
    Link(R.drawable.ic_link),
    Lock(R.drawable.ic_lock),
    LockClock(R.drawable.ic_lock_clock),
    LockOpen(R.drawable.ic_lock_open),
    MoreVert(R.drawable.ic_more_vert),
    OpenInNew(R.drawable.ic_open_in_new),
    Palette(R.drawable.ic_palette),
    PauseCircle(R.drawable.ic_pause_circle),
    PersonAlert(R.drawable.ic_person_alert),
    PushPin(R.drawable.ic_push_pin),
    PushPinFilled(R.drawable.ic_push_pin_fill),
    QrCodeScanner(R.drawable.ic_qr_code_scanner),
    RadioButtonUnchecked(R.drawable.ic_radio_button_unchecked),
    Refresh(R.drawable.ic_refresh),
    Search(R.drawable.ic_search),
    SearchOff(R.drawable.ic_search_off),
    Settings(R.drawable.ic_settings),
    Share(R.drawable.ic_share),
    Smartphone(R.drawable.ic_smartphone),
    SwapHoriz(R.drawable.ic_swap_horiz),
    Sync(R.drawable.ic_sync),
    SyncProblem(R.drawable.ic_sync_problem),
    SystemUpdate(R.drawable.ic_system_update),
    Timer(R.drawable.ic_timer),
    Troubleshoot(R.drawable.ic_troubleshoot),
    Visibility(R.drawable.ic_visibility),
    VisibilityOff(R.drawable.ic_visibility_off),
    Warning(R.drawable.ic_warning),
}

/**
 * Draws [icon]. Decorative glyphs pass `contentDescription = null`. The default tint is the
 * content colour; the default size is 24 dp.
 */
@Composable
fun Glyph(
    icon: SnippetsIcon,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = Dimens.icon,
) {
    Icon(
        painter = painterResource(icon.resId),
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}
