# 雨课堂多账号签到

独立 Android 客户端，用于保存多个雨课堂账号、复用登录 session，并把同一份课堂二维码/暗号并发提交给多个账号。

## 已实现

- 多账号管理，支持编辑、删除和清除已保存的密码，以及标准、荷塘、长江、黄河四个区域。
- 密码登录：调用 APK 中确认存在的 `/api/v3/user/login/app`。
- 微信扫码补登：在微信中确认后校验会话，加密写入成功后才显示“会话已保存”。
- 使用 Android Keystore + AES-GCM 加密保存账号、密码、Cookie 和 session。
- 启动时一键校验并登录全部启用账号。
- 随时单独或批量检查登录态；失效时优先密码补登，失败可扫码补登。
- 一次扫描课堂二维码后，立即并发为所有账号提交。
- 支持 5 位课堂暗号、6 位班级邀请码的手工输入。
- GitHub Actions 构建、zipalign 检查、APK 签名验证并上传 APK artifact。

## 使用方法

1. 到 GitHub **Releases** 的预发行版下载 `.apk`。也可在对应 GitHub Actions 运行中下载 `yuketang-multi-debug-apk`。
2. 安装 APK，添加多个账号并选择正确区域。
3. 点击“一键全部登录”。密码登录失败或触发验证码时，使用对应账号的“扫码补登”。
4. 点击“扫码并同时为全部账号签到”，扫描教师展示的课堂二维码。
5. 查看每个账号的独立结果。若平台判定动态码不可复用，需要让该账号单独补登并手动扫码。

编辑备注或密码会保留当前会话；更改账号或区域会清除旧会话，需要重新登录。若所选区域的密码登录接口返回 HTTP 500，请先在该区域的雨课堂官方网页验证登录，或在应用内对该账号扫码补登。

## 重要限制

- 原始 `雨课堂_1.3.6.apk` 的业务逻辑在 Flutter AOT `libapp.so` 中，直接改 APK 或做 Xposed hook 的维护成本高；该文件的 DEX CRC 与 APK v2 摘要也不一致，不适合作为重签名基线。本项目因此采用独立伴生 APK。
- 动态二维码可能绑定扫码账号、设备或单次会话。客户端会一字不改地把同一份码并发提交，但无法绕过服务端风控。
- “请求成功”基于服务端响应；不同学校/课堂可能使用动态码、定位签到或额外身份绑定，仍需按课堂规则操作。
- 本项目不是官方客户端。请遵守学校规定、平台条款和当地法律，仅用于本人有权管理的账号。

## 构建

工作流：`.github/workflows/android.yml`。

构建完成后会执行：

- `:app:assembleDebug`
- `:app:testDebugUnitTest`（模拟登录响应，不连接真实账号）
- `zipalign -c -v 4`
- `apksigner verify --verbose --print-certs`
- `aapt dump badging`
- 生成 SHA-256

推送到 `main` 或手动运行工作流时，只有构建和验证成功才发布 `v<版本>-pre.<运行序号>.<尝试次数>`，附 APK 和 SHA-256。它不会被标记为正式最新版。

本机不需要安装 Android SDK 或执行编译。

不同的 Actions 构建可能使用不同的调试签名，无法覆盖安装。卸载旧版会清空旧版的本地账号、密码和会话。

## 逆向记录

接口、请求体、扫码分支和 session 逻辑见 [`docs/REVERSE_ENGINEERING.md`](docs/REVERSE_ENGINEERING.md)。

## 许可与来源

项目代码为 MIT。协议研究交叉参考了 MIT 许可的 `thuhollow2/yuketang` 和 `powercess/yuketang-mcp`，详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。

