# 雨课堂 1.3.6 逆向与实现记录

## APK 结论

- 包名：`com.xuetangx.ykt`
- versionName：`1.3.6`
- versionCode：`1900`
- minSdk / targetSdk：`29 / 36`
- 业务主体：Flutter release AOT，`lib/arm64-v8a/libapp.so`，Dart VM `3.11.5`
- Java/DEX 层：FlutterActivity、方法通道、推送、存储插件和虚拟机检测，不包含完整登录/签到业务
- AOT 可恢复字符串包括：`scan_url`、`scan_type`、`/api/v3/app/scan`、`/api/v3/lesson/checkin`、`/api/v3/user/login/app`、`/api/v3/user/login/app-web-pre-info`

所提供 APK 的 `classes.dex`、`classes2.dex` ZIP CRC 与中央目录不一致，APK v2 内容摘要也未通过复算。它不应作为直接修改和重新签名发布的基线。

## 区域

| 区域 | Host |
| --- | --- |
| 标准 | `www.yuketang.cn` |
| 荷塘 | `pro.yuketang.cn` |
| 长江 | `changjiang.yuketang.cn` |
| 黄河 | `huanghe.yuketang.cn` |

四个区域的路径基本一致，但 Cookie/session 相互隔离。

## 登录

### 微信扫码登录

1. `GET /api/v3/user/login/app-web-pre-info` 获取 `data.qrContent` 和 `data.token`。二维码有效期约 5 分钟。
2. 将 `qrContent` 渲染成二维码，用微信确认。
3. `POST /api/v3/user/login/app-web-login`，JSON `{"token":"..."}`。这是长轮询；确认响应可能直接发放会话 Cookie。若已返回会话，不再重复换取。
4. 只有确认响应未返回会话且提供了 `UserID`、`Auth`，才走现有 `/pc/web_login` 兼容分支。检查该响应的 Cookie（包括重定向响应）；不自动转发登录凭据。
5. 校验会话，再加密写入对应账号；成功写入后才提示“会话已保存”。扫码凭据不保存。

旧版兼容链路是 `wss://<host>/wsapp/`，先发 `requestlogin`，再用同样的 `UserID/Auth` 换 Cookie。

### 密码登录

APK AOT 字符串池恢复了 `/api/v3/user/login/app` 的字段：`mobile_number`、`e-mail`、`password`、`hcaptchaToken`。

客户端据此发送：

```json
{
  "mobile_number": "手机号",
  "password": "密码",
  "hcaptchaToken": ""
}
```

邮箱账号把 `mobile_number` 换成 `e-mail`。原 APK 的密码登录包含腾讯验证码和 hCaptcha 路径；独立客户端的直连接口未接入这些回调。

密码登录请求沿用原 APK 网络配置中确认的普通请求头：`User-Agent: Android`、`xtbz: ykt`、`x-client: app`、`xtua: client=app`；不复制私有设备标识或验证凭据。扫码登录不更改请求头。收到 HTTP 5xx 时显示失败阶段、HTTP 状态和可用的数字业务码，不展示原始响应，也不标记为密码错误。

### 应用内官方网页登录

在应用自己的 WebView 中打开所选区域的 `/web`，由用户在官方页面输入密码并完成验证。用户选择“保存会话”后，只取该次 WebView 建立的会话字段，用同区域的用户信息接口核验，补登时还会核对已有的用户 ID。校验通过后才加密保存。不读取默认浏览器的登录态，不采集网页密码或验证码结果，不向其他区域转发会话字段。

## 登录态验证

优先：

```http
GET /v2/api/web/userinfo
Cookie: sessionid=...; csrftoken=...
```

有效时 `errcode=0`。`401000`、`401002` 表示 session 不存在或未携带。

备用：

```http
GET /api/v3/user/basic-info
```

`code=0` 为有效，`code=50000` 通常为 `UNAUTHENTICATED`。只在明确失效时作废旧会话并提示补登；一般权限错误、限流、网络错误和 5xx 不会被直接当作会话失效。

## 退出当前会话

网页版的“退出”操作使用 `GET /pc/web_logout`。客户端只在对应区域发送当前账号的 Cookie，不跟随重定向。随后用原 Cookie 校验会话，只有确认失效时才清除本机会话并暂停批量操作。未验证设备列表的展示或历史记录是否同步移除。

## 扫码分流

APK 的扫码页把原始内容放进 `scan_url`，调用：

```http
POST /api/v3/app/scan
Content-Type: application/json

{"scan_url":"<扫描原文>"}
```

响应中的 `scan_type` 在 AOT 中对应以下分支：

| scan_type | 后续动作 |
| --- | --- |
| `checkin` | 提交课堂签到 |
| `enterlesson` | 进入课堂 |
| `joinclassroom` | 加入班级 |
| `location_checkin_setup` | 位置签到初始化 |
| 无类型 / `qrUrl` | 打开服务器返回的雨课堂链接 |

本项目在 8 秒动态码窗口内直接并发调用该接口，不先做登录态检查，避免过期。若响应包含 `lessonId`，立即调用：

```http
POST /api/v3/lesson/checkin

{"source":14,"lessonId":"...","joinIfNotIn":true}
```

失败时兼容公开项目中使用的 `source=5` 请求体。

## 课堂暗号

5 位且首位为数字：

```http
POST /api/v3/lesson/notkn/checkin
{"source":14,"inviteCode":"12345"}
```

5 位且首位不是数字：

```http
POST /api/lesson/web_check_in
{"source":14,"invite_code":"ABCDE"}
```

6 位班级邀请码：

```http
POST /v/course_meta/join_classroom
{"id":"ABC123"}
```

写请求携带完整 Cookie 和 `X-CSRFToken`（来自 `csrftoken` Cookie）。

## 进入课堂

签到成功通常返回响应头 `Set-Auth`，以及 JSON：

```json
{
  "code": 0,
  "msg": "OK",
  "data": {
    "lessonToken": "...",
    "identityId": 123456
  }
}
```

课堂 WebSocket：

```text
wss://<host>/wsapp/
```

```json
{
  "op": "hello",
  "userid": 123456,
  "role": "student",
  "auth": "<lessonToken>",
  "lessonid": "<lessonId>"
}
```

`Set-Auth` 用于后续 HTTP 的 `Authorization: Bearer <value>`。

## 多账号实现

- 每个账号独立保存 `Region`、标识、加密密码、完整 Cookie、`UserID/Auth`。
- 每个请求显式携带对应账号的 Cookie，不共享全局 CookieJar。
- 登录和校验并发上限为 8，扫码签到的首批并发上限为 16。
- 动态码扫描后立即并发提交；任何账号失败都保留独立结果，不阻断其他账号。
- 密码、Cookie、session 整体使用 Android Keystore AES-256-GCM 加密。

## 尚未验证的风险

- `/api/v3/app/scan` 的具体响应字段在不同课堂类型下可能变化；客户端使用深度字段提取并保留通用 URL 跟随逻辑。
- 动态码是否允许同一签名 URL 被多个账号复用由服务端决定。
- 直连密码登录不处理人机验证；可改用应用内官方网页或扫码补登。各区域实际验证码与终端 WebView 的兼容性需要真机确认。
- 定位签到和学校身份绑定不在当前自动提交范围内。

