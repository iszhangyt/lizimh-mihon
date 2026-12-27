# 栗子漫画（Lizimh）Mihon 扩展

面向 **Mihon / Komikku** 及兼容阅读器的「栗子漫画」第三方中文扩展源码仓库，基于 Keiyoushi 新一代 `KeiSource` 框架构建，支持通过 GitHub Actions 使用**固定签名证书**自动编译并发布独立 Mihon 插件商店索引。

---

## 核心特性

- **动态域名发现与容灾切换**：启动时通过 DoH（Google / AliDNS）查询加密 DNS TXT 记录自动获取最新接口域名；内置主站与备用站，单次请求失败自动故障转移，也支持在扩展设置中手动指定自定义域名或镜像站。
- **新版 `$jp$` 图片本地无损解码**：从远程配置 `/app/api/configv3` 动态解析普通图床与 `$jp$` 图床，默认走主力线路并在本地无损解码混淆字节（`xorshift32` 前 64 KiB + GF(2) 高斯消元反解种子），不经过第三方压缩代理；同时支持在设置中切换 `fmimg` 明文直连备用。
- **完整登录与阅读支持**：
  - 旧格式无 `$jp$` 章节支持**免登录游客探测**阅读。
  - 新版 `$jp$` 章节支持配置栗子账号密码自动登录（或手填官方 `authorization` 凭证），Token 过期时当次无缝重登并重试。
  - 内置**自动领取官方广告奖励**开关（默认开启），遇到阅读时长不足提示时自动登记奖励并重试（每日上限与冷却仍受服务端控制）。
- **丰富的 Mihon 原生体验**：
  - 热门排行、最新更新、关键词搜索。
  - 动态拉取远程题材列表（带离线兜底），支持按**分类 / 连载状态 / 题材**组合筛选。
  - 完整详情元数据、相关推荐（`more_comics`）、URL 深度链接解析、章节封面与单话/番外/单行本分组过滤。

---

## 首次配置：生成固定签名并配置 GitHub Secrets

为了保证今后每次打包出来的 APK 都能在 Mihon 里**直接覆盖更新**（不会提示「签名冲突」），必须只生成一次 Keystore 并保存到 GitHub Secrets 中。

### 第 1 步：生成固定签名文件（仅需执行一次）

你可以任选下面两种方式之一生成 `signingkey.jks`：

#### 方式 A：使用本地的 `keytool`（已装 JDK）或在线/Linux 环境

```bash
keytool -genkeypair -v \
  -keystore signingkey.jks \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000 \
  -alias lizimh \
  -dname "CN=Lizimh Extension, OU=Mihon, O=Personal, L=Unknown, ST=Unknown, C=CN"
```

按提示输入并牢记 **Keystore 密码** 和 **Key 密码**（建议两者设为相同，方便管理）。

> **重要**：请妥善备份 `signingkey.jks` 和密码，切勿提交到 Git 仓库（`.gitignore` 已自动忽略 `*.jks`）。

#### 方式 B：将 `signingkey.jks` 转为 Base64 字符串

- **Windows PowerShell**：
  ```powershell
  [Convert]::ToBase64String([IO.File]::ReadAllBytes("signingkey.jks")) | Set-Clipboard
  ```
  执行后 Base64 内容已复制到剪贴板。

- **Linux / macOS**：
  ```bash
  base64 -w 0 signingkey.jks
  # macOS 使用：base64 -i signingkey.jks | tr -d '\n'
  ```

### 第 2 步：在 GitHub 仓库中添加 4 个 Secrets

打开你的 GitHub 仓库 → **Settings → Secrets and variables → Actions → New repository secret**，依次添加以下 4 项：

| Secret 名称 | 填写内容 |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | 上一步转换得到的 `signingkey.jks` Base64 字符串 |
| `KEY_STORE_PASSWORD` | 生成 Keystore 时设置的库密码 |
| `ALIAS` | 密钥别名（例如上例中的 `lizimh`） |
| `KEY_PASSWORD` | 密钥密码 |

### 第 3 步：确认 Actions 写入权限

打开你的 GitHub 仓库 → **Settings → Actions → General → Workflow permissions**，确认已勾选 **Read and write permissions**（用于自动推送 `repo` 分支和创建 GitHub Release）。

---

## 打包与发布流程

本仓库内置 [build-and-release.yml](.github/workflows/build-and-release.yml) 工作流：

1. **日常代码校验**：推送到 `main` 分支或发起 PR 时，自动编译 Release APK 并运行 `spotlessCheck` 和 `lintRelease` 校验，不发布商店索引。
2. **正式发版（二选一）**：
   - **手动触发**：在 GitHub 仓库页面进入 **Actions → 编译、签名并发布栗子漫画扩展 → Run workflow**，保持勾选「发布到 repo 分支并创建 GitHub Release」，点击运行。
   - **标签触发**：先在 [src/zh/lizimh/build.gradle.kts](src/zh/lizimh/build.gradle.kts) 中把 `versionCode` 递增（如 `1` → `2`），提交后推送版本标签：
     ```bash
     git tag v1.6.2
     git push origin v1.6.2
     ```
3. **发版安全保障**：正式发布时会强制校验 4 个签名 Secrets 存在，并用 `apksigner` 核对产出的 APK 签名指纹与固定 Keystore 完全一致，绝不误用临时签名发版；校验通过后自动更新独立 `repo` 分支并创建 GitHub Release。

---

## 在 Mihon 中订阅安装

首次发版成功后，将以下链接中的 `<你的用户名>/<你的仓库名>` 替换为你的实际 GitHub 仓库路径：

```text
https://raw.githubusercontent.com/<你的用户名>/<你的仓库名>/repo/index.min.json
```

安装步骤：

1. 打开 Mihon → **更多 → 设置 → 浏览 → 插件商店**（Extension repos）。
2. 点击右下角 **添加**，粘贴上面的 `index.min.json` 链接并确认。
3. 返回 **浏览 → 插件**，下拉刷新，找到 **Lizimh** 并安装。
4. 首次安装如提示「未受信任」，点击该插件并选择 **信任**；之后每次发版都可在 Mihon 内一键覆盖更新。

---

## 扩展内设置说明

在 Mihon 中进入 **浏览 → 中文 → 栗子漫画 → 右上角设置**：

- **自定义域名 / 镜像站点**：默认自动选择并自动故障转移，一般保持默认即可。
- **用户名（邮箱）与密码**：阅读新版 `$jp$` 章节时填写；仅保存在本机，登录时直连官方 HTTPS 接口。
- **官方凭证 authorization（选填）**：已有官方 JWT 时可直接填入（优先于账号密码）。
- **自动领取广告奖励**：默认开启，遇到阅读时长不足提示会自动登记官方奖励并重试。
- **图片线路**：默认「自动（`$jp$` 走 t2 主力线路并本地无损解码）」；如主力线路波动，可切换为「`$jp$` 走 fmimg 明文直连（备用）」。
- **章节列表显示**：默认「单话 + 番外」，可按需切换为「全部」或「单行本 + 番外」。

---

## 免责声明

本项目仅供个人学习与技术研究使用，不托管任何漫画图片或受版权保护的内容，也不收集任何用户账号数据。请遵守所在地法律法规及目标平台使用条款。
