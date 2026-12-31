<div align="center">

<img src="src/zh/lizimh/res/mipmap-xxxhdpi/ic_launcher.png" width="96" alt="栗子漫画图标" />

# 栗子漫画（Lizimh）Mihon 扩展

**面向 Mihon / Komikku 及兼容阅读器的中文漫画扩展与独立插件商店**

[![Latest Release](https://img.shields.io/github/v/release/iszhangyt/lizimh-mihon?style=flat-square)](https://github.com/iszhangyt/lizimh-mihon/releases/latest)
[![Extension Repo](https://img.shields.io/badge/Mihon%20Repo-repo%20分支-blue?style=flat-square)](https://github.com/iszhangyt/lizimh-mihon/tree/repo)
[![License](https://img.shields.io/github/license/iszhangyt/lizimh-mihon?style=flat-square)](LICENSE)

</div>

---

## 安装扩展

### 方式一：通过 Mihon 插件商店订阅（推荐，支持自动检测更新）

在 Mihon / Komikku 中添加以下插件商店链接（对应本仓库自动维护的 [`repo` 分支](https://github.com/iszhangyt/lizimh-mihon/tree/repo)）：

```text
https://raw.githubusercontent.com/iszhangyt/lizimh-mihon/repo/index.min.json
```

安装步骤（以 Mihon 中文界面为例）：

1. 打开 Mihon，进入 **更多 → 设置 → 浏览 → 插件商店**（不同分支可能叫「扩展仓库」或 `Extension repos`）。
2. 点击右下角 **添加**，粘贴上面的 `index.min.json` 链接并确认。
3. 返回 **浏览 → 插件**，下拉刷新列表，找到 **Lizimh** 并点击安装。
4. 首次安装如提示「未受信任」，点击该插件并选择 **信任**。

> 本仓库每次正式发版均使用同一固定签名证书，后续有新版时可直接在 Mihon 内一键覆盖更新，无需卸载重装。

### 方式二：手动下载 APK 安装

前往 [GitHub Releases](https://github.com/iszhangyt/lizimh-mihon/releases/latest) 下载最新的 `tachiyomi-zh.lizimh-v*.apk`，在手机上直接安装，并在 Mihon 中信任该插件。

---

## 使用说明

1. 安装完成后，在 Mihon 中进入 **浏览 → 中文 → 栗子漫画**。
2. **浏览、热门、最新、筛选、搜索、详情、相关推荐与章节目录**均无需登录，开箱即用。
3. **阅读章节**：
   - **旧格式章节**：无需登录，扩展会自动探测图片页码供阅读。
   - **新版 `$jp$` 章节**：需要登录栗子漫画账号。请进入 **栗子漫画 → 右上角菜单 → 设置**，填写：
     - **用户名（邮箱）**：你的栗子漫画注册邮箱
     - **密码**：对应账号密码
     - **官方凭证 authorization（选填）**：如已有官方 App 的 JWT 凭证也可直接填入（优先于账号密码）
4. 扩展会在凭证过期时自动重新登录；若服务端提示阅读时长不足且已开启「自动领取广告奖励」（默认开启），扩展会自动登记官方广告奖励并重试（每日上限与冷却仍由服务端控制）。

### 扩展内设置项说明

在 **栗子漫画 → 右上角菜单 → 设置** 中可按需调整（所有设置项修改后均实时生效，无需重启）：

- **自定义域名**：默认自动通过加密 DNS TXT 发现最新可用接口域名；如需手动输入未收录域名或自建反代，可直接在此填写。
- **用户名（邮箱）与密码 / authorization**：仅保存在本机 Mihon 的 `SharedPreferences` 中，登录时直连官方 HTTPS 接口，不经过任何第三方服务器；修改邮箱或密码会自动清除旧登录缓存。
- **阅读时长不足时自动领取广告奖励**：默认开启，可按个人习惯随时关闭。
- **四个核心域名设置（默认均为「自动」，其余选项根据服务端最新响应动态加载）**：
  - **接口域名（API）**：默认自动（综合 DoH 发现、自定义域名与主备站 `https://mh.lizimh.net` / `https://cdn.xn--49sp21ev1t.com` 容灾切换），也可手动指定列表中的任意可用接口站。
  - **封面图片域名**：默认自动跟随 `/app/api/configv3` 的 `pic_domain`（当前为 `https://x0.lizimh.net`），遇 403/404/410 时自动刷新配置并兜底重试。
  - **章节图片域名**：默认自动跟随 `img_generator` 当前启用的主力线路（当前为大陆 CDN `http://img.xn--49sp21ev1t.com`，不经过压缩代理、保留原图画质并本地无损解码）；也可手动切换至服务端动态启用的其他线路、明文直连备用（`https://fmimg.lizimh.net/jp`）或封面域名排障。
  - **明文兜底域名**：默认自动跟随 `new_app_cover_img_domain`（当前为 `https://fmimg.lizimh.net/jp`），用于解码失败、404 兜底及旧格式章节免登录探测。
- **章节列表显示**：默认 **单话 + 番外**（无单话时显示全部），也可切换为 **全部** 或 **单行本 + 番外**，各类型分组倒序显示不穿插。

---

## 核心特性

- **动态域名发现与容灾切换**：启动时通过 AliDNS 优先的四路并发 DoH 查询加密 DNS TXT 记录并并发验活最新接口域名，支持主/备站与自定义域名故障转移。
- **服务端配置全动态同步与自愈**：从 `/app/api/configv3` 动态解析封面、章节加密线路与明文备用域名（含 6 小时 TTL 定期刷新、失败指数退避、403/404/410 拦截器按需刷新与最多一次换域兜底，以及明文 HTTP 受限环境自动降级 HTTPS），服务端再换域名无需发版即可自动跟上。
- **新版 `$jp$` 图片 64 KiB 流式无损解码**：仅缓冲并解码文件前 64 KiB、其余明文部分流式转发，采用四级回退（响应头种子 → 官方同款 FNV-1a-32 路径推导 → GF(2) 已知文件头逐字节反解 → 明文域名流式兜底）。
- **完整阅读与 Mihon 特性支持**：支持旧格式章节免登录 0 字节 `HEAD` 探测、账号自动登录与 401 无缝重登、自动领取广告奖励、章节名真实话数解析、动态远程题材 + 连载状态 + 类别组合筛选、相关推荐、URL 深度链接与章节封面。

---

## 维护者指南：固定签名配置与发版流程

<details>
<summary>点击展开：首次配置固定签名 Secrets 与 GitHub Actions 发版步骤</summary>

### 1. 生成固定签名证书（仅需做一次）

```bash
keytool -genkeypair -v \
  -keystore signingkey.jks \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000 \
  -alias lizimh \
  -dname "CN=Lizimh Extension, OU=Mihon, O=Personal, L=Unknown, ST=Unknown, C=CN"
```

将 `signingkey.jks` 转为 Base64（切勿将 `.jks` 文件提交到仓库，`.gitignore` 已忽略）：

- **Windows PowerShell**：
  ```powershell
  [Convert]::ToBase64String([IO.File]::ReadAllBytes("signingkey.jks")) | Set-Clipboard
  ```
- **Linux / macOS**：
  ```bash
  base64 -w 0 signingkey.jks
  # macOS: base64 -i signingkey.jks | tr -d '\n'
  ```

### 2. 配置 GitHub Secrets 与权限

1. 在仓库 **Settings → Secrets and variables → Actions** 添加 4 个 Secrets：
   - `SIGNING_KEYSTORE_BASE64`：`signingkey.jks` 的 Base64 字符串
   - `KEY_STORE_PASSWORD`：Keystore 密码
   - `ALIAS`：密钥别名（如 `lizimh`）
   - `KEY_PASSWORD`：密钥密码
2. 在 **Settings → Actions → General → Workflow permissions** 勾选 **Read and write permissions**。

### 3. 日常校验与发版

工作流位于 [.github/workflows/build-and-release.yml](.github/workflows/build-and-release.yml)：

- **推送到 `main` / PR**：自动执行格式检查、编译、Lint 与签名校验，不发布商店索引。
- **正式发版**：
  1. 在 [src/zh/lizimh/build.gradle.kts](src/zh/lizimh/build.gradle.kts) 中将 `versionCode` 递增（如 `1` → `2`，对应版本 `1.6.2`）并提交到 `main`。
  2. 推送对应 `v*` 标签（如 `git tag v1.6.2 && git push origin v1.6.2`），或在 GitHub **Actions → Run workflow** 手动触发。
  3. CI 会校验 APK 签名指纹与固定 Keystore 一致，自动更新 `repo` 分支（含 `index.min.json`、`repo.json`、APK、图标及 `README.md`）并创建 GitHub Release。

</details>

---

## 免责声明

本项目仅供个人学习与技术研究使用，不托管任何漫画图片或受版权保护的内容，也不收集或上传任何用户账号数据。请遵守所在地法律法规及目标平台使用条款。
