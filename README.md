# Files

基于 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [VFiles](https://github.com/Victor-root/VFiles) 深度定制的 Android 开源文件管理器（包名 `app.personal.files`，支持 Android 8.0+，兼容手机、平板与 Android TV）。

---

## 核心功能

### 界面与导航
- **Material 3 界面**：保留原版简洁干净的视觉风格，支持 Material You 动态取色、深色/纯黑夜间模式、列表/网格切换与隐藏系统杂项文件夹。
- **多标签页**：单标签时保持原版纯净顶栏；打开多个标签后右上角出现数字切换按钮，可弹出底部抽屉查看路径、切换、关闭或快捷新开本地与远程目录，每个标签独立记住滚动位置。
- **平级分类与文件预览图**：侧边栏内置最近文件、下载、文档、安装包、压缩包和图库，几个常用分类与存储平级共用侧边栏并带顶部快速切换；分类列表支持图片、视频帧、音频封面、APK/XAPK/APKS 应用图标、PDF 首页以及常见办公文档与纯文本的缩略预览。
- **搜索、排序与定位**：支持自然数字排序、单目录独立排序记忆，以及从分类或搜索结果一键定位到所在文件夹并高亮。

### 内置文件查看器
可在 **设置 → 默认应用** 中自由选择使用内置查看器或外部应用：
- **图片与媒体**：图片缩放浏览、左右滑动切图与聚合图库（含 PSD 与主流相机 RAW 轻量预览）；内置视频播放器与支持后台控制的音乐播放器。
- **文档与表格**：支持 PDF（逐页/连续缩放）、Word/DOC/ODT/RTF、PPT/ODP、Excel/XLS/ODS/CSV/TSV 电子表格，以及 OFD（电子发票/公文）、XMind 思维导图、HTML、Markdown、EML/MHTML 网页邮件与 Jupyter Notebook。
- **阅读与开发工具**：流畅阅读大体积 TXT、代码、日志与配置文件（支持自动识别编码、章节目录、语法高亮与编辑切换），支持 EPUB/MOBI/AZW3 电子书、CBZ/CBR/CB7/CBT 漫画、BT 种子、名片/日历、证书、SQLite 数据库、字体及十六进制查看。
- **压缩包直览**：无需解压即可直接浏览 ZIP、7Z、RAR、TAR、ISO、XAPK 等压缩包并预览内部文件。

### 远程存储与传输
- **多协议挂载**：支持本地存储、外接 U 盘/SD 卡（配合 Shizuku 或 Root 可访问 `Android/data`）、SMB、SFTP、FTP（含内置 FTP 服务器）、WebDAV、S3 兼容对象存储（B2、R2、OSS、COS、AWS、MinIO 等）、Google Drive 原生直连，以及 **夸克网盘 / 123 云盘 / UC 网盘 / 光鸭云盘** 原生挂载（支持网页/账密登录与导入 Token/Cookie、分片与秒传上传、流式/Range 预览下载及侧边栏容量展示）。
- **跨存储传输**：支持任意存储间一键复制或移动（目标选择器内可直接新建文件夹），同服务器复制自动走服务端直拷。
- **远程体验优化**：
  - **目录缓存与预加载**：支持开关远程目录内存缓存（已浏览目录秒开并后台刷新，下拉可强制刷新），并可在设置中自选「直接跳转 / 等 300ms / 先加载 / 自定义时长」。
  - **文件本地缓存**：预览过的远程与压缩包文件会按设定上限（默认 512 MB）缓存在本地，结合服务端下发的 MD5/ETag 去重，重复打开无需重新下载。

> 各云存储配置说明见 [docs/CLOUD_STORAGE_TODO.md](docs/CLOUD_STORAGE_TODO.md)；如需将本应用设为系统默认文件选择器（支持 Shizuku 或 ADB），参考应用内 **设置** 或 [docs/systempicker-integration.md](docs/systempicker-integration.md)。

---

## 本地构建

参考 [keystore.properties.example](keystore.properties.example) 配置签名后运行 `./gradlew :app:assembleRelease`（Windows 为 `.\gradlew.bat :app:assembleRelease`），产物输出至 `app/build/outputs/apk/release/`。

---

## 致谢与许可

基于 [Hai Zhang](https://github.com/zhanghai) 的 [Material Files](https://github.com/zhanghai/MaterialFiles) 与 [Victor-root](https://github.com/Victor-root) 的 [VFiles](https://github.com/Victor-root/VFiles) 开发，移除遥测与云备份。项目遵循 **GNU General Public License v3.0** 协议，详见 [LICENSE](LICENSE)。
