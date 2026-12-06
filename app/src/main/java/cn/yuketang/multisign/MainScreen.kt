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
    var showAddDialog by remember { mutableStateOf(false) }
    var editingAccountId by remember { mutableStateOf<String?>(null) }
    var deletingAccountId by remember { mutableStateOf<String?>(null) }
    var manualCode by remember { mutableStateOf("") }
    val operationsBusy = state.busy || state.accountWritePending
    val openAddAccount = {
        viewModel.clearAccountEditError()
        showAddDialog = true
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let(viewModel::scanAndCheckIn)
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

            item {
                PrimaryActions(
                    busy = operationsBusy,
                    onLoginAll = viewModel::loginAll,
                    onCheckAll = viewModel::checkAll,
                    onScan = { scanner.launch(scanOptions) }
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
                    autoLogin = state.autoLoginOnLaunch,
                    onAutoLoginChange = viewModel::setAutoLoginOnLaunch,
                    onAdd = openAddAccount
                )
            }

            if (state.accounts.isEmpty()) {
                item {
                    EmptyAccountsCard(onAdd = openAddAccount)
                }
            } else {
                items(state.accounts, key = { it.id }) { account ->
                    AccountCard(
                        account = account,
                        busy = operationsBusy,
                        editingEnabled = !state.accountWritePending,
                        onToggle = { viewModel.toggleAccount(account.id, it) },
                        onCheck = { viewModel.checkOne(account.id) },
                        onLogin = { viewModel.loginOne(account.id) },
                        onQrLogin = { viewModel.beginQrLogin(account.id) },
                        onEdit = {
                            viewModel.clearAccountEditError()
                            editingAccountId = account.id
                        },
                        onDelete = {
                            viewModel.clearAccountEditError()
                            deletingAccountId = account.id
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
                    text = "说明：动态二维码可能绑定扫码账号或单次会话。应用会立即把同一份码并发提交给所有账号；若平台拒绝复用，请让每个账号分别补登或手工扫码。",
                    color = Muted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }
    }

    if (showAddDialog) {
        AccountEditorDialog(
            existing = null,
            saving = state.accountWritePending,
            error = state.accountEditError,
            onDismiss = { showAddDialog = false },
            onSave = { viewModel.addAccount(it) { showAddDialog = false } }
        )
    }

    val editing = state.accounts.firstOrNull { it.id == editingAccountId }
    if (editing != null) {
        AccountEditorDialog(
            existing = editing,
            saving = state.accountWritePending,
            error = state.accountEditError,
            onDismiss = { editingAccountId = null },
            onSave = { viewModel.updateAccount(it) { editingAccountId = null } }
        )
    }

    val deleting = state.accounts.firstOrNull { it.id == deletingAccountId }
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { if (!state.accountWritePending) deletingAccountId = null },
            title = { Text("删除账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("确定删除 ${deleting.title} 及其本机密码和会话吗？")
                    if (state.accountEditError.isNotBlank()) {
                        Text(state.accountEditError, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.removeAccount(deleting.id) { deletingAccountId = null } },
                    enabled = !state.accountWritePending
                ) { Text(if (state.accountWritePending) "正在删除…" else "删除") }
            },
            dismissButton = {
                TextButton(onClick = { deletingAccountId = null }, enabled = !state.accountWritePending) {
                    Text("取消")
                }
            }
        )
    }

    state.qrLogin?.let { qr ->
        QrLoginDialog(qr = qr, onCancel = viewModel::cancelQrLogin)
    }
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
                "保存多个账号 session，一次扫码并发提交签到。密码与 Cookie 使用 Android Keystore 加密保存在本机。",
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
            Text("扫码并同时为全部账号签到", fontWeight = FontWeight.Bold)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(onClick = onLoginAll, enabled = !busy) { Text("一键全部登录") }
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
    autoLogin: Boolean,
    onAutoLoginChange: (Boolean) -> Unit,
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
                    Switch(checked = autoLogin, onCheckedChange = onAutoLoginChange)
                    Spacer(Modifier.width(6.dp))
                    Text("启动时自动全部登录", color = Muted, fontSize = 13.sp)
                }
            }
            Button(onClick = onAdd) { Text("添加账号") }
        }
    }
}

@Composable
private fun EmptyAccountsCard(onAdd: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("还没有账号", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("先添加账号。密码可留空，之后用微信扫码补登。", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onAdd) { Text("添加第一个账号") }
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
    onLogin: () -> Unit,
    onQrLogin: () -> Unit,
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
                    Text("${maskIdentifier(account.identifier)} · ${account.region.label}", color = Muted, fontSize = 13.sp)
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
                    account.session.hasSession && account.password.isNotBlank() -> "已保存 session 与加密密码"
                    account.session.hasSession -> "已保存 session；无密码时用扫码补登"
                    account.password.isNotBlank() -> "已保存加密密码，尚未取得 session"
                    else -> "尚未登录；可密码登录或微信扫码补登"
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
                Button(onClick = onLogin, enabled = !busy) { Text("登录") }
                OutlinedButton(onClick = onCheck, enabled = !busy) { Text("检查") }
                OutlinedButton(onClick = onQrLogin, enabled = !busy) { Text("扫码补登") }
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
    val storedPassword = if (sameIdentity) existing?.password.orEmpty() else ""

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (existing == null) "添加账号" else "编辑账号") },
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
                    label = { Text(if (storedPassword.isNotEmpty() && !clearPassword) "新密码（留空保留）" else "密码（可留空）") },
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
                Text(
                    if (existing != null && !sameIdentity) {
                        "更改账号或区域后，不会沿用旧密码和会话，需要重新登录。"
                    } else {
                        "密码和会话加密保存在本机；卸载应用或清除数据后无法恢复。"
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
                enabled = identifier.isNotBlank() && !saving
            ) { Text(if (saving) "正在保存…" else "保存") }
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
        title = { Text("扫码补登 · ${qr.accountTitle}") },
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
                Text("请用对应账号扫码，将确认留在微信中完成。不要转发登录二维码。", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onCancel, enabled = !qr.saving) { Text("取消") } }
    )
}

private fun stateColors(state: SessionState): Pair<Color, Color> = when (state) {
    SessionState.VALID -> Color(0xFFDCFCE7) to Color(0xFF166534)
    SessionState.INVALID -> Color(0xFFFEE4E2) to Color(0xFFB42318)
    SessionState.NEEDS_QR -> Color(0xFFFFF4D6) to Color(0xFF8A5A00)
    SessionState.LOGGING_IN -> Color(0xFFE0F2FE) to Color(0xFF075985)
    SessionState.NETWORK_ERROR -> Color(0xFFFEF3C7) to Color(0xFF92400E)
    SessionState.UNKNOWN -> Color(0xFFE9EEF5) to Color(0xFF475569)
}

