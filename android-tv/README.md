# Android TV 独立工程 (`android-tv/`)

原生 Java 实现，最低 API 23，仅面向 Android TV / 电视盒子（`armeabi-v7a`），与 `android-mobile/` 完全分离、独立演进、互不同步。

- 构建命令：`python -X utf8 scripts/build_android_tv.py`
- 版本清单：`android-tv/edition-versions.json`
- 更新通道：`android-tv`（应用包名保持 `com.pilipala.marcomovie`，通过 `EDITION=tv` 与手机端隔离）
- 详细构建与测试命令见 [docs/BUILD.md](../docs/BUILD.md)。

电视端的 ExoPlayer、HLS、DASH、RTSP 和 OkHttp 数据源固定为 AndroidX Media3 1.10.0，Maven 文件和 SHA-256 见 [media-dependencies.json](media-dependencies.json)。FFmpeg 6.1.6 音频扩展保留 TrueHD 声道和拖动修补。VP9 和 AV1 分别使用原有的 32 位 libvpx 1.15.2 和 libgav1 0.19.0。TV 构建从固定源码编译两个 JNI 适配库，按 Media3 1.10 的 64 位字段读写帧缓冲句柄。解码引擎的来源和哈希见 [provenance.json](src/main/assets/decoder-licenses/provenance.json)，接口改动见 [构建脚本](build_media3_video_jni.py)。

应用没有默认配置地址或内置内容列表。`src/main/assets` 包含运行库、拼音词典及对应许可，不含影视资源或第三方内容插件载荷。

## 首页模块

已有订阅的电视可以在「设置 → 片源与直播 → 首页模块」导入 `.marco-home.json` 文件。
模块按钮出现在首页片库的线路切换按钮右侧，选择按钮时才请求片单。
点击海报进入通用详情，由现有可搜索片源匹配影片。
在同签名覆盖升级后，支持该接口的版本会继续读取已安装模块及其配置。
在「设置 → 片源与直播 → 首页模块」可以修改模块配置或移除模块。

当前格式为 JSON，字段为：

- `version` 固定为 `1`。
- `id` 为稳定标识，使用小写字母、数字和短横线，最长 40 字符。重导相同
  ID 会更新脚本，保留已填写的配置。
- `title` 为首页按钮文本，最长 24 字符。电视端最多安装三个模块。
- `inputs` 为可选对象，键名对应脚本接收的配置，值为设置页中的字段名称。
  声明的字段都填写后，模块即可运行。
- `script` 为 UTF-8 JavaScript 模块源码，导出 `home(settings)`，
  返回 `{ list: [...] }`，条目使用 `vod_id`、`vod_name`、`vod_pic`、
  `vod_year`、`vod_content` 等影片字段。

本地模块会在 JavaScript 宿主运行，只导入可信文件。可选的
[豆瓣示例](examples/douban-watchlist.marco-home.json)安装后，在对应模块设置里填写
个人主页 `/people/<ID>/` 中的 ID。示例每次开启模块最多拉取 20 条「想看」。
