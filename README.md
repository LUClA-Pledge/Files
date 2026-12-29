<div align="center">

<img src="art/launcher_icon-web.png" width="108" alt="Files" />

# Files

**保留质感文件的简洁与轻量，同时真正胜任日常主力使用**

基于 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [VFiles](https://github.com/Victor-root/VFiles) 深度定制的 Android 开源文件管理器

[![Release](https://img.shields.io/github/v/release/LUClA-Pledge/Files?style=flat-square&label=Release&color=4C8BF5)](https://github.com/LUClA-Pledge/Files/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/LUClA-Pledge/Files/releases)
[![APK Size](https://img.shields.io/badge/APK-~12%20MB-00BFA5?style=flat-square)](#核心特性)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose%20M3-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](#本地构建)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square)](./LICENSE)

[初衷](#初衷) · [核心特性](#核心特性) · [内置查看器](#内置文件查看器) · [远程与网盘](#远程存储与网盘挂载) · [下载与构建](#下载与安装)

</div>

---

## 初衷

一直很喜欢原版 **质感文件（Material Files）** 的视觉质感——干净、克制、响应快、没有多余的广告和花哨功能。但在日常主力使用时，原版过于精简，缺少常用分类、顺手的多标签和丰富的内置预览；后来找到了优秀的衍生项目 **VFiles**，体验好了很多，但面对国内常用网盘直连以及更多日常文档格式时，依然不够趁手。

因此有了这个版本：
- **不破坏原味质感**：保留 Material 3 简洁干净的界面风格，日常操作不喧宾夺主。
- **坚持轻量体积**：所有新增格式解析与网盘协议均以纯 Kotlin 零重型 SDK 实现，Release 包体积控制在 **12 MB 左右**，不引入动辄数十 MB 的第三方引擎。
- **补齐高频刚需**：把日常高频使用的国内网盘挂载、老版办公文档、电子发票、思维导图和主流电子书/漫画预览一次性补全，开箱即用。

---

## 核心特性

- **多标签与高效导航**：单标签时保持原版纯净顶栏；打开多个标签后右上角出现数字切换器，支持底部抽屉查看路径、切换、关闭与独立滚动位置记忆。
- **平级分类与文件缩略图**：侧边栏集成最近文件、下载、文档、安装包、压缩包与图库，支持图片、视频帧、音频封面、APK/XAPK/APKS 图标、PDF 首页及常见文档/文本预览图。
- **自然排序与一键定位**：支持自然数字排序、单目录独立排序记忆，以及从分类或搜索结果一键跳转定位并高亮原文件。
- **完整远程体验**：内置目录内存缓存与自定义预加载时长；远程预览文件按上限（默认 512 MB）本地缓存，并结合服务端 MD5/ETag 自动去重，重复打开零流量秒开。
- **压缩包直览**：无需解压即可浏览 ZIP、7Z、RAR、TAR、ISO、XAPK 等压缩包并直接预览内部文件。

---

## 内置文件查看器

可在 **设置 → 默认应用** 中自由选择使用内置查看器或外部应用（以下格式均以纯 Kotlin 轻量实现，不引入重型第三方库）：

| 类别 | 支持格式 | 说明 |
| :--- | :--- | :--- |
| **图片与媒体** | JPG / PNG / WebP / GIF / SVG / **PSD** / **相机 RAW**（DNG/CR2/CR3/NEF/ARW 等） | 缩放浏览、滑动切图与聚合图库；PSD 支持合成图解码，RAW 支持提取内嵌高清预览图；内置音视频播放器 |
| **现代办公文档** | PDF、DOCX / ODT / RTF、XLSX / ODS / CSV / TSV、PPTX / ODP | PDF 支持逐页/连续缩放；支持表格检索、单元格查看与演示文稿卡片浏览 |
| **老版 Office（只读）** | **DOC / XLS / PPT** | 纯 Kotlin OLE2 二进制流解析，直接复用现有文档、表格与幻灯片界面快速阅览 |
| **发票与导图** | **OFD**、**XMind** | OFD 按毫米坐标渲染电子发票/公文（文字、表格线与二维码/图片）；XMind 支持大纲树与缩略图预览 |
| **网页与笔记** | HTML / XHTML、Markdown、EML / MHTML、Jupyter Notebook（`.ipynb`） | 沙盒化主题渲染，支持一键切换至源码编辑 |
| **电子书与漫画** | EPUB、**MOBI / AZW3 / AZW**、CBZ / CBR / **CB7 / CBT** | 支持章节目录、深浅色阅读主题、字号调节与阅读进度记忆（不支持 DRM 加密电子书） |
| **开发与结构化** | TXT / 日志 / 代码（含常见配置）、BT 种子、VCF/ICS、证书、SQLite、字体、十六进制 | 大文件流畅阅读、自动编码识别、语法高亮与就地编辑切换 |

---

## 远程存储与网盘挂载

支持任意已挂载存储之间一键复制或移动（目标选择器内支持直接新建文件夹），同服务器/同协议支持服务端直拷或零流量移动：

| 存储 / 协议 | 认证与接入方式 | 支持能力 |
| :--- | :--- | :--- |
| **国内网盘（原生直连）** | **夸克网盘** / **UC 网盘**：内置 WebView 登录或导入 Cookie<br>**123 云盘**：账密登录、WebView 登录或导入 Token<br>**光鸭云盘**：账密登录或导入 Token（可选 Refresh Token） | 个人盘浏览、流式/Range 预览下载、分片上传与秒传、新建/重命名/移动/删除、侧边栏容量配额、服务端 MD5 缓存去重 |
| **Google Drive** | Google Play Services 原生授权 | 流式分片上传、Range 读取、同盘服务端移动/复制、Docs/Sheets/Slides 导出预览 |
| **S3 兼容对象存储** | Access Key / Secret Key（Backblaze B2、R2、OSS、COS、AWS、MinIO 等） | AWS SigV4 签名、8 MiB 分片上传、Range 随机读、同桶服务端直拷 |
| **标准局域网 / 协议** | SMB、SFTP、FTP（含内置 FTP 服务器）、WebDAV（含坚果云、OpenList/AList 等预设） | 完整读写、同服直拷、目录与文件缓存 |
| **本地与外接存储** | 内置存储、U 盘 / SD 卡、Shizuku / Root（访问 `Android/data`） | 完整文件管理与本地直览 |

> 各云存储详细配置说明见 [docs/CLOUD_STORAGE_TODO.md](docs/CLOUD_STORAGE_TODO.md)；如需将本应用设为系统默认文件选择器（支持 Shizuku 或 ADB），参考应用内 **设置** 或 [docs/systempicker-integration.md](docs/systempicker-integration.md)。

---

## 下载与安装

- **直接安装**：前往 [Releases](https://github.com/LUClA-Pledge/Files/releases) 下载最新签名 APK 安装（支持 Android 8.0+，兼容手机、平板与 Android TV）。

<details>
<summary><b>本地构建说明</b></summary>

1. 参考 [keystore.properties.example](keystore.properties.example) 在根目录配置签名文件 `keystore.properties` 与密钥库。
2. 在项目根目录执行构建命令：

```bash
# Linux / macOS
./gradlew :app:assembleRelease

# Windows PowerShell
.\gradlew.bat :app:assembleRelease
```

产物输出至 `app/build/outputs/apk/release/`。

</details>

---

## 致谢与许可

基于 [Hai Zhang](https://github.com/zhanghai) 的 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [Victor-root](https://github.com/Victor-root) 的 [VFiles](https://github.com/Victor-root/VFiles) 开发，移除遥测与云备份。项目遵循 **GNU General Public License v3.0** 协议，详见 [LICENSE](LICENSE)。
