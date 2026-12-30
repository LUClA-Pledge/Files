<div align="center">

<img src="art/launcher_icon-web.png" width="96" alt="Files" />

# Files

干净、轻量的 Android 文件管理器，基于 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [VFiles](https://github.com/Victor-root/VFiles) 自用魔改

[![Release](https://img.shields.io/github/v/release/LUClA-Pledge/Files?style=flat-square&label=Release&color=4C8BF5)](https://github.com/LUClA-Pledge/Files/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/LUClA-Pledge/Files/releases)
[![APK](https://img.shields.io/badge/APK-~9.5%20MB-00BFA5?style=flat-square)](https://github.com/LUClA-Pledge/Files/releases)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square)](./LICENSE)

</div>

---

## 为什么做这个版本

我一直很喜欢原版 **质感文件（Material Files）** 的手感，界面干净、没广告、反应也快。但当主力文件管理器用时还是觉得太素了，比如没有常用分类、多标签切换，很多常见文件也得跳去别的 App 打开。后来找到了 **VFiles**，日常用顺手了很多，不过平时免不了要挂几个国内网盘，偶尔还会遇到老版 Office、电子发票、思维导图或者 Kindle 电子书，还是差了一点。

所以干脆基于 VFiles 自己改了一版。底子还是原来那个干净轻量的质感文件，arm64-v8a 安装包压在 **9.5 MB** 左右，只是把平时用得上的网盘直连和文件预览都补齐了，装这一个基本就够用。

---

## 平时用起来是什么样的

- **好看也顺手**：延续 Material 3 动态取色和深色/纯黑夜间模式，单标签时和原版一样干净，多开几个目录后会多出标签切换，每个标签各自记住滚动位置。
- **常用分类直接进**：侧边栏能直接看最近文件、下载、文档、安装包、压缩包和图库，列表里能直接显示视频帧、音频封面、APK 图标以及常见文档和文本的预览图。
- **压缩包不用解压就能看**：ZIP、7Z、RAR、TAR、ISO、XAPK 这些都可以像普通文件夹一样直接点进去看里面的内容，加密 ZIP / RAR / RAR5 / 7Z 也支持弹窗输入密码浏览和解压。
- **远程目录和文件缓存**：刷过的远程文件夹会缓存在内存里，再点进去不用干等；预览过的远程文件也会缓存在本地，重复打开不用再下一次。

---

## 不用装一堆 App，这些都能直接看

在 **设置 → 默认应用** 里，每类文件都可以自由选择用内置查看器还是交给外部应用打开：

| 类型 | 支持格式 |
| :--- | :--- |
| **图片与影音** | 常见图片、SVG、**PSD**、**相机 RAW**（DNG / CR2 / CR3 / NEF / ARW 等）；内置视频与音乐播放器 |
| **办公文档** | PDF、Word（DOCX / **DOC** / ODT / RTF）、Excel（XLSX / **XLS** / ODS / CSV / TSV）、PPT（PPTX / **PPT** / ODP） |
| **发票与导图** | **OFD**（电子发票 / 公文）、**XMind** 思维导图 |
| **电子书与漫画** | EPUB、**MOBI / AZW3 / AZW**（无加密）、CBZ / CBR / **CB7 / CBT** |
| **文本与开发** | TXT、日志、各类代码与配置（支持自动识别编码、高亮与编辑）、HTML、Markdown、EML / MHTML、Jupyter Notebook |
| **其他** | BT 种子、VCF 名片、ICS 日历、证书、SQLite 数据库、字体、十六进制查看 |

> 注：老版 Office（`.doc` / `.xls` / `.ppt`）为只读快速预览，需要编辑建议切到外部 WPS 或 Office；`.psd` 与相机 RAW 侧重快速看图，并非完整修图解析。

---

## 能挂哪些网盘和服务器

支持在不同存储之间直接复制或移动文件，目标路径里也能随手新建文件夹：

- **国内网盘直连**：**阿里云盘**（备份盘 / 资源库）、**天翼云盘**（个人云 / 家庭云）、**夸克网盘**、**123 云盘**、**UC 网盘**、**光鸭云盘**、**蓝奏云**（支持网页登录自动捕获凭证、账密登录或导入 Token / Cookie；支持上传、下载、另存为直达、在线预览和侧边栏容量显示）。
- **其他云盘与对象存储**：Google Drive、S3 兼容存储（Backblaze B2、Cloudflare R2、阿里云 OSS、腾讯云 COS、AWS S3、MinIO 等）。
- **局域网与通用协议**：SMB、SFTP、FTP（含内置 FTP 服务器）、WebDAV（内置坚果云、OpenList / AList 等预设）。
- **本地与外接存储**：手机内置存储、U 盘 / SD 卡，配合 Shizuku 或 Root 可访问 `Android/data`。

---

## 下载与构建

- **直接安装**：在 [Releases](https://github.com/LUClA-Pledge/Files/releases) 下载最新 APK（支持 Android 8.0+，手机、平板和 Android TV 都能用）。

<details>
<summary>自己编译</summary>

参考 [keystore.properties.example](keystore.properties.example) 配好签名后，在根目录运行：

```bash
# Linux / macOS
./gradlew :app:assembleRelease

# Windows
.\gradlew.bat :app:assembleRelease
```

打包结果在 `app/build/outputs/apk/release/`。如需要把应用设为系统默认文件选择器，可参考 [docs/systempicker-integration.md](docs/systempicker-integration.md)；各云存储配置要点见 [docs/CLOUD_STORAGE_TODO.md](docs/CLOUD_STORAGE_TODO.md)。

</details>

---

## 致谢与协议

感谢 [Hai Zhang](https://github.com/zhanghai) 的 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [Victor-root](https://github.com/Victor-root) 的 [VFiles](https://github.com/Victor-root/VFiles)。本项目遵循 **GNU General Public License v3.0** 协议，详见 [LICENSE](LICENSE)。
