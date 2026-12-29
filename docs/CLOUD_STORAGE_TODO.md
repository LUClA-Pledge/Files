# 云盘挂载配置与 OneDrive 后续待办

本文档记录 `Files`（包名 `app.personal.files`）当前的云盘挂载配置要点，以及后续补充 OneDrive 原生直连的开发提醒。

---

## 一、已实现并可直接使用的云存储

### 1. WebDAV（含常用云盘预设）
- 入口：侧边栏 → **添加存储空间…** → **WebDAV 服务器**
- 已内置快捷预设：坚果云、InfiniCLOUD、Koofr、Nextcloud、OpenList / AList。
- 跨存储与同服优化：同服务器复制直接走 WebDAV 服务端 `COPY`（零客户端流量），支持 128 KB 异步双缓冲流水线。

### 2. S3 兼容对象存储（原生兼容 Backblaze B2）
- 入口：侧边栏 → **添加存储空间…** → **S3 / Backblaze B2 / R2**
- 已内置预设：Backblaze B2、Cloudflare R2、阿里云 OSS、腾讯云 COS、AWS S3、MinIO。
- 特性：纯 AWS SigV4 签名、8 MiB 分片上传（Multipart Upload，符合 B2 最小 5 MiB 要求）、HTTP Range 随机读取（支持视频/PDF/漫画流式预览）、同桶服务端直拷（`x-amz-copy-source`）。
- **Backblaze B2 填写参数对照**：
  - **Endpoint 地址**：在 B2 控制台 Bucket 详情页查看，格式如 `s3.us-west-004.backblazeb2.com` 或 `s3.eu-central-003.backblazeb2.com`
  - **区域（Region）**：与 Endpoint 中间段一致，如 `us-west-004` / `eu-central-003`
  - **存储桶（Bucket）**：你的 B2 Bucket 名称
  - **Access Key ID**：B2 Application Key 的 `keyID`
  - **Secret Access Key**：B2 Application Key 的 `applicationKey`
  - **Path-Style 模式**：保持开启（默认）

### 3. Google Drive（原生直连）
- 入口：侧边栏 → **添加存储空间…** → **Google Drive**
- 实现方式：复用 Google Play Services `AuthorizationClient` + Drive REST API v3（无 Drive SDK 体积膨胀），支持 Resumable 流式分片上传、Range 随机读取、同盘零流量服务端移动/复制、401 自动静默续期，以及 Google Docs/Sheets/Slides 自动导出查看。
- **首次使用前必须在 Google Cloud Console 完成以下配置**：
  1. 打开你在 `GptImagePlayground` 使用的同一个 Google Cloud 项目（确保已启用 **Google Drive API**）。
  2. 进入 **APIs & Services → Credentials → Create Credentials → OAuth client ID**。
  3. 应用类型选择 **Android**，填写：
     - **Package name**：`app.personal.files`
     - **SHA-1 certificate fingerprint**：`20:41:CC:BE:AF:AE:8E:D7:AC:29:D9:75:19:BC:F7:D8:EF:57:3B:6A`
     - （备用 SHA-256：`88:01:35:DB:A0:3B:77:F9:C0:D2:49:4D:51:27:E8:F2:39:C2:81:58:2B:24:E2:20:1D:BD:34:E4:B8:36:4B:9C`）
  4. 确认 OAuth Consent Screen 中已将你的 Google 账号加入 **Test users**，且允许作用域 `https://www.googleapis.com/auth/drive`。
  5. 签名密钥位于项目根目录 `signing.jks`（配置在 `keystore.properties`，均已在 `.gitignore` 中排除），请自行备份这两个文件以便后续覆盖升级。

---

## 二、后续待办：OneDrive 原生直连

> **提醒**：OneDrive 暂未在当前版本接入，后续按需补充。

### 推荐技术方案（零第三方重型 SDK，复用现有 OkHttp）
1. **认证方式：OAuth 2.0 Authorization Code + PKCE（Public Client）**
   - 在 Microsoft Entra ID（Azure App Registrations）免费创建个人应用：
     - 账户类型选 `Accounts in any organizational directory and personal Microsoft accounts`（或仅个人账户 `consumers`）。
     - 添加平台 **Mobile and desktop applications**，注册自定义回调 URI：`app.personal.files://oauth/onedrive`。
   - App 内允许用户填写自己的 `Client ID`（或写入默认配置），点击登录后拉起系统浏览器 / Custom Tab 完成授权并回跳，使用 `code_verifier` 换取 `access_token` + `refresh_token`（无需 `client_secret`）。
   - 请求作用域：`Files.ReadWrite.All offline_access User.Read`。

2. **文件接口：Microsoft Graph API v1.0**
   - 列目录：`GET /me/drive/root:/{path}:/children`（处理 `@odata.nextLink` 分页）
   - 元数据：`GET /me/drive/root:/{path}`
   - 下载 / Range 读取：`GET /me/drive/root:/{path}:/content`（跟随 302 到下载直链）
   - 小文件上传（≤ 4 MiB）：`PUT /me/drive/root:/{path}:/content`
   - 大文件分片上传（> 4 MiB）：`POST /me/drive/root:/{path}:/createUploadSession` + 320 KiB 倍数分片（推荐 4 MiB）`PUT`
   - 同盘服务端直拷：`POST /me/drive/root:/{path}:/copy`
   - 同盘零流量移动/重命名：`PATCH /me/drive/root:/{path}`
   - 删除：`DELETE /me/drive/root:/{path}`

3. **代码接入清单（参照 `provider/s3` 与 `provider/gdrive`）**
   - 新增 `app/src/main/java/me/zhanghai/android/files/provider/onedrive/`（`OneDriveModels.kt`、`OneDriveClient.kt`、`OneDriveFileSystem.kt`、`OneDriveFileSystemProvider.kt`）
   - 新增 `app/src/main/java/me/zhanghai/android/files/storage/OneDriveStorage.kt` 与 `EditOneDriveScreen.kt`
   - 在 `AndroidManifest.xml` 注册 `app.personal.files://oauth/onedrive` 回调 Activity / intent-filter
   - 在 `FileSystemProviders.kt`、`AppInitializers.kt`、`AddStorageDialog.kt` 注册 `OneDriveFileSystemProvider`
