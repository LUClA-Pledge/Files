# 分类页与图库相册优化总结

日期：2026-12-31

## 一、背景与解决的问题

1. **文档页无法按文件类别单独列出，且大量 PDF 被截断读不到**
   - 原实现将 `.json` / `.xml` / `.yaml` / `.log` 等高频噪音与办公文档混在一条 SQL 中，按修改时间倒序截断前 2000 条，导致大量 PDF 被挤出列表；且未匹配 `MIME_TYPE = 'application/pdf'`，也缺少 MediaStore 盲区兜底。
2. **分类页一级胶囊视觉突兀、与顶栏标题重复**
   - 原页面顶部标题与下方一排描边胶囊信息重复且层次割裂。
3. **QQ / 微信等应用下载目录里的 APK 读不到**
   - MediaStore 排除 `Android/data`，且 `.nomedia` 或刚下载未扫描的文件不会被索引。
4. **Telegram / QQ / 微信等应用缓存媒体在图库中看不到，且相册浏览体验欠佳**
   - 图库此前仅依赖 `MediaStore.Images` / `MediaStore.Video`，无法读取 `Android/data` 下的应用媒体；相册默认 2 列不方便查找；打开大相册存在主线程分组卡顿及重复 Key 风险；大量 Shizuku 跨进程大视频同时抽帧会导致缩略图卡灰。
5. **文档与分类页首次加载缓慢**
   - 全盘目录遍历阻塞了首屏返回，且 `MediaStore.Files` 查询未按 `MEDIA_TYPE` 过滤，对几十万条媒体记录逐行做前导通配符 `LIKE` 匹配。

---

## 二、核心改动清单

### 1. 文档二级子分类与方案 A 极简顶栏（已提交 `e5df24d6`）
- `app/src/main/java/me/zhanghai/android/files/category/FileCategory.kt`
  - 新增 `DocumentSubCategory`：`全部`、`PDF`、`Word`、`Excel`、`PPT`、`电子书`、`文本`、`配置与日志`；将 `.json` / `.xml` / `.yaml` / `.yml` / `.log` 独立到 `配置与日志`，补全 `.wps` / `.et` / `.dps` / `.mobi` / `.azw3` / `.ofd` / `.xmind`。
- `app/src/main/java/me/zhanghai/android/files/ui/AppScaffold.kt`
  - 为 `AppScaffold` / `AppTopAppBar` 新增可选 `titleContent`，避免在分类页重复包裹整套 `TopAppBar`。
- `app/src/main/java/me/zhanghai/android/files/category/FileCategoryScreen.kt`
  - 移除原孤立的一级胶囊栏；点击顶栏标题（如 `文档 ▾` / `文档 · PDF ▾`）丝滑展开悬浮圆角面板，内含分段式一级切换与流式二级子分类，再次点击标题、遮罩区或按返回键自动收回。
- `app/src/main/res/values/strings.xml`、`app/src/main/res/values-zh-rCN/strings.xml`
  - 补充文档子分类中英文文案。

### 2. 图库独立应用相册补扫（已提交 `f651a660`）
- `app/src/main/java/me/zhanghai/android/files/gallery/MediaStoreGallery.kt`、`Gallery.kt`
  - 新增 `Telegram Video`、`Telegram Images`、`QQ`、`WeChat`、`WhatsApp Video`、`WhatsApp Images` 独立相册补扫（支持直读与 Root/Shizuku 通道），仅放进图库“相册”标签页，不污染主“照片”时间线。
- `app/src/main/java/me/zhanghai/android/files/gallery/GalleryThumbnailFetcher.kt`、`GalleryActions.kt`
  - 兼容非 MediaStore 文件的缩略图读取与删除逻辑（走 `FileJobService.delete` 并刷新图库，避免调用 `MediaStore.createTrashRequest` 崩溃）。

### 3. 加载速度、相册列数与稳定性优化（本次提交）
- `app/src/main/java/me/zhanghai/android/files/util/MediaStoreLibrary.kt`
  - 新增可选 `loadSupplementary` 两阶段发射机制：首屏优先秒出 MediaStore 查询结果，后台异步静默合并补扫数据。
- `app/src/main/java/me/zhanghai/android/files/category/MediaStoreCategory.kt`
  - 文档 / 安装包 / 压缩包 SQL 最前面增加 `MEDIA_TYPE IN (0, 6)`（跳过照片/视频/音频行），文档上限设为 `2000`；文件系统补扫改为异步高频目录浅层扫描 + QQ/TIM/微信接收目录，修复 Android 11+ 空数组跳过 Root/Shizuku 的问题。
- `app/src/main/java/me/zhanghai/android/files/gallery/GalleryScreen.kt`、`GalleryGrid.kt`
  - 相册网格改为可调列数（默认 3 列，支持 2~5 列双指捏合缩放与顶栏网格按钮切换，并持久化记忆）。
  - 大相册（> 200 项）日期分组移至 `Dispatchers.Default` 异步计算，移除大网格 `animateItem()`，并将 `GridMedia.key` 改为全局唯一的 `media.uri.toString()`，消除打开大相册卡死风险；隐藏时长为 `0` 的视频 `0:00` 文本。
- `app/src/main/java/me/zhanghai/android/files/gallery/GalleryThumbnailFetcher.kt`、`MediaStoreGallery.kt`
  - 非 MediaStore 视频缩略图改为 2 路 `Semaphore` 并发限流 + 取首帧（`0L` + `OPTION_CLOSEST_SYNC`），避免大量大视频同时堵塞 Shizuku Binder 通道；扫描 `Android/data` 时先按后缀过滤再查文件属性，减少无效 IPC。

---

## 三、实机验证与使用说明

- **构建验证**：已通过 `:app:assembleRelease` 编译，产物位于 `app/build/outputs/apk/release/Files-v2.1.0.apk`。
- **设备实测**：已通过 ADB 覆盖安装至 Redmi K70（Android 16）与平板，并完成 Shizuku 启动验证。
- **权限说明**：Android 11+ 读取 `Android/data` 下的 Telegram / QQ / 微信私有目录需在 **设置 → 高级与系统 → Root 策略** 选择 **自动**，并配合 Shizuku（建议通过 USB 启动一次，断 Wi-Fi 不掉）或 Root 使用。
