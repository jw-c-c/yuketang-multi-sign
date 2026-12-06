package cn.yuketang.multisign

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.BarcodeEncoder

private val Teal = Color(0xFF0F766E)
private val TealDark = Color(0xFF115E59)
private val Mint = Color(0xFFDDF5EF)
private val Ink = Color(0xFF17202B)
private val Muted = Color(0xFF64748B)
private val Paper = Color(0xFFF5F8FB)

private enum class AccountAction { ADD, ADD_WEB, ADD_PASSWORD, ADD_QR, EDIT, RELOGIN, RELOGIN_PASSWORD, LOGOUT, DELETE }
private data class AccountDialog(val action: AccountAction, val accountId: String? = null)
private enum class EditorMode { ADD, EDIT, RELOGIN }

@Composable
fun YuketangMultiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Teal,
            onPrimary = Color.White,
            primaryContainer = Mint,
            onPrimaryContainer = TealDark,
            surface = Color.White,
            background = Paper,
            onSurface = Ink,
            outline = Color(0xFFD6DEE8),
            error = Color(0xFFB42318)
        ),
        content = content
    )
}

@Composable
fun MainScreen(state: UiState, viewModel: MainViewModel) {
    var dialog by remember { mutableStateOf<AccountDialog?>(null) }
    var manualCode by remember { mutableStateOf("") }
    val operationsBusy = state.busy || state.accountWritePending
    val needsRelogin = state.accounts.filter {
        it.participatesInBatch && !it.session.hasSession &&
            (it.state == SessionState.INVALID || it.state == SessionState.NEEDS_QR)
    }
    val openAddAccount = {
        viewModel.clearAccountEditError()
        dialog = AccountDialog(AccountAction.ADD)
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        viewModel.handleCameraScan(result.contents)
    }
    val scanOptions = remember {
        ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("扫描雨课堂签到二维码")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Paper) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                HeroHeader()
            }

            if (state.busy) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        Text("正在处理…", color = Muted)
                    }
                }
            }

            if (state.statusMessage.isNotBlank()) {
                item {
                    StatusBanner(message = state.statusMessage, onDismiss = viewModel::clearStatus)
                }
            }

            if (needsRelogin.isNotEmpty()) {
                item {
                    val first = needsRelogin.first()
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${needsRelogin.size} 个账号需要补登。其他有效会话仍可签到。",
                            modifier = Modifier.weight(1f), color = Muted, fontSize = 13.sp
                        )
                        TextButton(
                            onClick = { dialog = AccountDialog(AccountAction.RELOGIN, first.id) },
                            enabled = !operationsBusy
                        ) { Text("去补登") }
                    }
                }
            }

            item {
                PrimaryActions(
                    busy = operationsBusy,
                    onLoginAll = viewModel::loginAll,
                    onCheckAll = viewModel::checkAll,
                    onScan = { viewModel.prepareCameraScan { scanner.launch(scanOptions) } }
                )
            }

            item {
                ManualCodeCard(
                    code = manualCode,
                    busy = operationsBusy,
                    onCodeChange = { manualCode = it.filter { ch -> ch.isLetterOrDigit() }.take(6) },
                    onSubmit = {
                        if (manualCode.isNotBlank()) viewModel.scanAndCheckIn(manualCode)
                    }
                )
            }

            item {
                AccountsHeader(
                    accountCount = state.accounts.size,
                    checkOnLaunch = state.checkOnLaunch,
                    onCheckOnLaunchChange = viewModel::setCheckOnLaunch,
                    canAdd = !operationsBusy,
                    onAdd = openAddAccount
                )
            }

            if (state.accounts.isEmpty()) {
                item {
                    EmptyAccountsCard(canAdd = !operationsBusy, onAdd = openAddAccount)
                }
            } else {
                items(state.accounts, key = { it.id }) { account ->
                    AccountCard(
                        account = account,
                        busy = operationsBusy,
                        editingEnabled = !state.accountWritePending,
                        onToggle = { viewModel.toggleAccount(account.id, it) },
                        onCheck = { viewModel.checkOne(account.id) },
                        onRelogin = { dialog = AccountDialog(AccountAction.RELOGIN, account.id) },
                        onLogout = { dialog = AccountDialog(AccountAction.LOGOUT, account.id) },
                        onEdit = {
                            viewModel.clearAccountEditError()
                            dialog = AccountDialog(AccountAction.EDIT, account.id)
                        },
                        onDelete = {
                            viewModel.clearAccountEditError()
                            dialog = AccountDialog(AccountAction.DELETE, account.id)
                        }
                    )
                }
            }

            if (state.results.isNotEmpty()) {
                item {
                    ResultsCard(results = state.results, onClear = viewModel::clearResults)
                }
            }

            item {
                Text(
                    text = "签到仅使用已启用且通过校验的会话。动态二维码若被平台拒绝复用，请遵循课堂规则分别操作。",
                    color = Muted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }
    }

    val selected = dialog
    val account = state.accounts.firstOrNull { it.id == selected?.accountId }
    val dismiss = { dialog = null }
    when (selected?.action) {
        AccountAction.ADD -> LoginMethodDialog(
            title = "添加账号",
            passwordLabel = "账号密码登录（应用内）",
            qrLabel = "扫码登录",
            enabled = !operationsBusy,
            onPassword = { dialog = AccountDialog(AccountAction.ADD_WEB) },
            onQr = { dialog = AccountDialog(AccountAction.ADD_QR) },
            onDismiss = dismiss
        )
        AccountAction.ADD_WEB -> LoginRegionDialog(
            title = "账号密码登录 · 选择区域",
            onDismiss = dismiss,
            enabled = !operationsBusy,
            onDirect = { dialog = AccountDialog(AccountAction.ADD_PASSWORD) }
        ) { region ->
            dismiss()
            viewModel.beginWebLogin(region)
        }
        AccountAction.ADD_PASSWORD -> AccountEditorDialog(
            existing = null,
            mode = EditorMode.ADD,
            saving = state.accountWritePending,
            error = state.accountEditError,
            onDismiss = dismiss,
            onSave = { entry -> viewModel.addAccount(entry) { dismiss(); viewModel.loginOne(entry.id) } }
        )
        AccountAction.ADD_QR -> LoginRegionDialog("扫码登录 · 选择区域", dismiss, !operationsBusy) { region ->
            dismiss()
            viewModel.beginQrAdd(region)
        }
        AccountAction.EDIT -> if (account != null) {
            AccountEditorDialog(
                existing = account,
                mode = EditorMode.EDIT,
                saving = state.accountWritePending,
                error = state.accountEditError,
                onDismiss = dismiss,
                onSave = { viewModel.updateAccount(it, dismiss) }
            )
        }
        AccountAction.RELOGIN -> if (account != null) {
            LoginMethodDialog(
                title = "补登 · ${account.title}",
                passwordLabel = "输入新账密（应用内）",
                qrLabel = "扫码补登",
                enabled = !operationsBusy,
                onSaved = if (account.hasSavedCredentials) ({ dismiss(); viewModel.loginOne(account.id) }) else null,
                onPassword = { dismiss(); viewModel.beginWebLogin(account.region, account.id) },
                onDirect = { dialog = AccountDialog(AccountAction.RELOGIN_PASSWORD, account.id) },
                onQr = { dismiss(); viewModel.beginQrLogin(account.id) },
                onDismiss = dismiss
            )
        }
        AccountAction.RELOGIN_PASSWORD -> if (account != null) {
            AccountEditorDialog(
                existing = account,
                mode = EditorMode.RELOGIN,
                saving = false,
                error = "",
                onDismiss = dismiss,
                onSave = { entry -> dismiss(); viewModel.loginOne(account.id, entry) }
            )
        }
        AccountAction.LOGOUT -> if (account != null) {
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("退出登录") },
                text = { Text("结束 ${account.title} 的当前会话？服务端确认后会清除本机会话并暂停该账号的批量操作，直到你手动补登。") },
                confirmButton = {
                    TextButton(onClick = { dismiss(); viewModel.logout(account.id) }, enabled = !operationsBusy) {
                        Text("退出登录")
                    }
                },
                dismissButton = { TextButton(onClick = dismiss) { Text("取消") } }
            )
        }
        AccountAction.DELETE -> if (account != null) {
            AlertDialog(
                onDismissRequest = { if (!state.accountWritePending) dismiss() },
                title = { Text("删除账号") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("删除 ${account.title} 及其本机密码和会话？删除不会向服务端退出；要结束会话，请先退出登录。")
                        if (state.accountEditError.isNotBlank()) {
                            Text(state.accountEditError, color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.removeAccount(account.id, dismiss) },
                        enabled = !state.accountWritePending
                    ) { Text(if (state.accountWritePending) "正在删除…" else "删除") }
                },
                dismissButton = {
                    TextButton(onClick = dismiss, enabled = !state.accountWritePending) { Text("取消") }
                }
            )
        }
        null -> Unit
    }

    state.qrLogin?.let { qr ->
        QrLoginDialog(qr = qr, onCancel = viewModel::cancelQrLogin)
    }
    state.webLogin?.let { web ->
        OfficialWebLoginDialog(web, onSave = viewModel::saveWebLogin, onCancel = viewModel::cancelWebLogin)
    }
}

@Composable
private fun LoginMethodDialog(
    title: String,
    passwordLabel: String,
    qrLabel: String,
    enabled: Boolean,
    onPassword: () -> Unit,
    onQr: () -> Unit,
    onDismiss: () -> Unit,
    onSaved: (() -> Unit)? = null,
    onDirect: (() -> Unit)? = null
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onSaved != null) {
                    OutlinedButton(onClick = onSaved, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                        Text("沿用已保存的账密")
                    }
                }
                OutlinedButton(onClick = onPassword, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                    Text(passwordLabel)
                }
                Button(onClick = onQr, modifier = Modifier.fillMaxWidth(), enabled = enabled) { Text(qrLabel) }
                if (onDirect != null) {
                    TextButton(onClick = onDirect, enabled = enabled) { Text("尝试直登并保存新账密") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun LoginRegionDialog(
    title: String,
    onDismiss: () -> Unit,
    enabled: Boolean,
    onDirect: (() -> Unit)? = null,
    onSelect: (Region) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Region.entries.forEach { region ->
                    OutlinedButton(onClick = { onSelect(region) }, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                        Text(region.label)
                    }
                }
                if (onDirect != null) {
                    TextButton(onClick = onDirect, enabled = enabled) { Text("手动保存账密并尝试直登") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun HeroHeader() {
    Card(
        colors = CardDefaults.cardColors(containerColor = TealDark),
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text("雨课堂 · 多账号签到", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                "管理多个账号，仅使用通过校验的会话签到。密码与 Cookie 加密保存在本机。",
                color = Color(0xFFCCFBF1),
                lineHeight = 20.sp
            )
        }
    }
}

@Composable
private fun PrimaryActions(
    busy: Boolean,
    onLoginAll: () -> Unit,
    onCheckAll: () -> Unit,
    onScan: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = onScan,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = Teal)
        ) {
            Text("扫码签到（仅有效会话）", fontWeight = FontWeight.Bold)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(onClick = onLoginAll, enabled = !busy) { Text("批量密码补登") }
            OutlinedButton(onClick = onCheckAll, enabled = !busy) { Text("检查全部登录态") }
        }
    }
}

@Composable
private fun ManualCodeCard(
    code: String,
    busy: Boolean,
    onCodeChange: (String) -> Unit,
    onSubmit: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("手动输入课堂暗号", fontWeight = FontWeight.SemiBold)
            Text("支持 5 位课堂暗号或 6 位班级邀请码，无需相机。", color = Muted, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = code,
                    onValueChange = onCodeChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("如 6CXASA") }
                )
                Button(onClick = onSubmit, enabled = !busy && code.isNotBlank()) { Text("提交") }
            }
        }
    }
}

@Composable
private fun AccountsHeader(
    accountCount: Int,
    checkOnLaunch: Boolean,
    onCheckOnLaunchChange: (Boolean) -> Unit,
    canAdd: Boolean,
    onAdd: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("账号列表 ($accountCount)", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = checkOnLaunch, onCheckedChange = onCheckOnLaunchChange)
                    Spacer(Modifier.width(6.dp))
                    Text("启动时检查登录态", color = Muted, fontSize = 13.sp)
                }
            }
            Button(onClick = onAdd, enabled = canAdd) { Text("添加账号") }
        }
    }
}

@Composable
private fun EmptyAccountsCard(canAdd: Boolean, onAdd: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("还没有账号", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("可以输入账号密码，也可以直接用微信扫码添加。", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onAdd, enabled = canAdd) { Text("添加第一个账号") }
        }
    }
}

@Composable
private fun AccountCard(
    account: Account,
    busy: Boolean,
    editingEnabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onCheck: () -> Unit,
    onRelogin: () -> Unit,
    onLogout: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val (bg, fg) = stateColors(account.state)
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(18.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(3.dp))
                    val identifier = if (account.identifier.isBlank()) "扫码添加" else maskIdentifier(account.identifier)
                    Text("$identifier · ${account.region.label}", color = Muted, fontSize = 13.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Switch(checked = account.enabled, onCheckedChange = onToggle, enabled = !busy)
                    Spacer(Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .background(bg, RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(account.state.label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (account.stateMessage.isNotBlank()) {
                Text(account.stateMessage, color = if (account.state == SessionState.INVALID) {
                    MaterialTheme.colorScheme.error
                } else {
                    Muted
                }, fontSize = 13.sp)
            }

            Text(
                when {
                    account.loginPaused -> "批量操作已暂停，手动补登后恢复"
                    account.session.hasSession && account.hasSavedCredentials -> "已加密保存会话与账密"
                    account.session.hasSession -> "已加密保存会话，未保存密码"
                    account.hasSavedCredentials -> "已加密保存账密，没有可用会话"
                    else -> "没有可用会话"
                },
                color = Muted,
                fontSize = 12.sp
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = onRelogin, enabled = !busy) { Text("补登") }
                OutlinedButton(onClick = onCheck, enabled = !busy && !account.loginPaused) { Text("检查") }
                if (account.session.hasSession) {
                    OutlinedButton(onClick = onLogout, enabled = !busy) { Text("退出登录") }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onEdit, enabled = editingEnabled) { Text("编辑") }
                TextButton(onClick = onDelete, enabled = editingEnabled) {
                    Text("删除", color = if (editingEnabled) MaterialTheme.colorScheme.error else Color.Unspecified)
                }
            }
        }
    }
}

@Composable
private fun ResultsCard(results: List<AccountResult>, onClear: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("本次结果", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = onClear) { Text("清除") }
            }
            results.forEachIndexed { index, result ->
                if (index > 0) HorizontalDivider(color = Color(0xFFE8EDF3))
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .size(9.dp)
                            .background(if (result.success) Teal else Color(0xFFD92D20), CircleShape)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(result.title, fontWeight = FontWeight.SemiBold)
                        Text(result.message, color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBanner(message: String, onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Mint)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(message, modifier = Modifier.weight(1f), color = TealDark, fontSize = 13.sp)
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }
}

@Composable
private fun AccountEditorDialog(
    existing: Account?,
    mode: EditorMode,
    saving: Boolean,
    error: String,
    onDismiss: () -> Unit,
    onSave: (Account) -> Unit
) {
    var identifier by remember(existing?.id) { mutableStateOf(existing?.identifier.orEmpty()) }
    var password by remember(existing?.id) { mutableStateOf("") }
    var displayName by remember(existing?.id) { mutableStateOf(existing?.displayName.orEmpty()) }
    var region by remember(existing?.id) { mutableStateOf(existing?.region ?: Region.STANDARD) }
    var showPassword by remember(existing?.id) { mutableStateOf(false) }
    var clearPassword by remember(existing?.id) { mutableStateOf(false) }
    val sameIdentity = existing != null && identifier.trim() == existing.identifier && region == existing.region
    val storedPassword = if (mode == EditorMode.EDIT && sameIdentity) existing?.password.orEmpty() else ""
    val canSubmit = when (mode) {
        EditorMode.ADD, EditorMode.RELOGIN -> identifier.isNotBlank() && password.isNotBlank()
        EditorMode.EDIT -> identifier.isNotBlank() || (existing?.identifier == "" && password.isEmpty())
    }
    val title = when (mode) {
        EditorMode.ADD -> "输入账密添加账号"
        EditorMode.EDIT -> "编辑账号"
        EditorMode.RELOGIN -> "输入新账密 · ${existing?.title.orEmpty()}"
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = identifier,
                    onValueChange = { identifier = it.trim() },
                    label = { Text("手机号或邮箱") },
                    enabled = !saving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        clearPassword = false
                        if (it.isEmpty()) showPassword = false
                    },
                    label = {
                        Text(when {
                            mode != EditorMode.EDIT -> "密码"
                            storedPassword.isNotEmpty() && !clearPassword -> "新密码（留空保留）"
                            else -> "密码（可留空）"
                        })
                    },
                    enabled = !saving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    visualTransformation = if (showPassword) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        if (password.isNotEmpty()) {
                            TextButton(onClick = { showPassword = !showPassword }, enabled = !saving) {
                                Text(if (showPassword) "隐藏" else "显示")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (storedPassword.isNotEmpty() && password.isEmpty()) {
                    TextButton(onClick = { clearPassword = !clearPassword }, enabled = !saving) {
                        Text(if (clearPassword) "撤销清除密码" else "清除已存密码")
                    }
                }
                if (mode != EditorMode.RELOGIN) {
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("备注名（可选）") },
                        enabled = !saving,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("区域", fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Region.entries.forEach { option ->
                            if (option == region) {
                                Button(onClick = { region = option }, enabled = !saving) { Text(option.label) }
                            } else {
                                OutlinedButton(onClick = { region = option }, enabled = !saving) { Text(option.label) }
                            }
                        }
                    }
                } else {
                    Text("区域：${region.label}", color = Muted, fontSize = 13.sp)
                }
                Text(
                    when {
                        mode == EditorMode.RELOGIN -> "登录和会话校验成功后才替换旧账密。"
                        mode == EditorMode.EDIT && !sameIdentity -> "更改账号或区域后，不会沿用旧密码和会话。"
                        else -> "密码和会话加密保存在本机；卸载应用或清除数据后无法恢复。"
                    },
                    color = Muted,
                    fontSize = 12.sp
                )
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val base = existing ?: Account(identifier = identifier)
                    onSave(
                        base.copy(
                            identifier = identifier.trim(),
                            password = password.ifEmpty { if (clearPassword) "" else storedPassword },
                            displayName = displayName.trim(),
                            region = region
                        )
                    )
                },
                enabled = canSubmit && !saving
            ) {
                Text(when {
                    saving -> "正在保存…"
                    mode == EditorMode.ADD -> "保存并尝试直登"
                    mode == EditorMode.RELOGIN -> "尝试直登并更新"
                    else -> "保存"
                })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } }
    )
}

@Composable
private fun QrLoginDialog(qr: QrLoginState, onCancel: () -> Unit) {
    val bitmap = remember(qr.qrContent) {
        qr.qrContent.takeIf { it.isNotBlank() }?.let { content ->
            runCatching { BarcodeEncoder().encodeBitmap(content, BarcodeFormat.QR_CODE, 640, 640) }.getOrNull()
        }
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("${if (qr.accountId == null) "扫码添加" else "扫码补登"} · ${qr.accountTitle}") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when {
                    qr.qrContent.isEmpty() || qr.saving -> CircularProgressIndicator()
                    bitmap != null -> Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "雨课堂登录二维码",
                        modifier = Modifier.size(280.dp)
                    )
                    else -> Text("二维码生成失败", color = MaterialTheme.colorScheme.error)
                }
                Text(qr.status, color = Muted, fontSize = 13.sp)
                Text("请用目标账号扫码并在微信中确认。不要转发登录二维码。", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onCancel, enabled = !qr.saving) { Text("取消") } }
    )
}

private fun stateColors(state: SessionState): Pair<Color, Color> = when (state) {
    SessionState.VALID -> Color(0xFFDCFCE7) to Color(0xFF166534)
    SessionState.INVALID -> Color(0xFFFEE4E2) to Color(0xFFB42318)
    SessionState.SIGNED_OUT -> Color(0xFFE9EEF5) to Color(0xFF475569)
    SessionState.NEEDS_QR -> Color(0xFFFFF4D6) to Color(0xFF8A5A00)
    SessionState.LOGGING_IN -> Color(0xFFE0F2FE) to Color(0xFF075985)
    SessionState.NETWORK_ERROR -> Color(0xFFFEF3C7) to Color(0xFF92400E)
    SessionState.UNKNOWN -> Color(0xFFE9EEF5) to Color(0xFF475569)
}

