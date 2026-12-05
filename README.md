# HGhub Clone

HGhub Clone 是一个短剧点播与浏览应用，包含**轻量化单进程服务端**（Python 标准库 + `openssl`，提供接口反代、封面解密及播放流代理）和**安卓客户端**（离线内置前端资源、全屏手势切集/切剧，支持 GitHub Actions 云端一键打包并自动发布 Release）。

---

## 一、推送代码并自动构建服务端镜像（GHCR）

1. 在 GitHub 创建一个仓库，并将本项目完整推送到 `main` 或 `master` 分支：
   ```bash
   git init
   git add .
   git commit -m "init"
   git branch -M main
   git remote add origin https://github.com/<你的GitHub用户名>/<仓库名>.git
   git push -u origin main
   ```
2. 推送后，GitHub 会自动触发工作流 `.github/workflows/docker-publish.yml`，在云端构建 `linux/amd64` 架构的 Docker 镜像并推送至 GitHub Container Registry（GHCR）：
   ```text
   ghcr.io/<你的GitHub用户名>/<仓库名>:latest
   ```
   > **说明**：`ghcr.io` 仓库名必须全部小写（工作流已自动转换）；也可进入 GitHub 仓库 **Actions → Build and Push Docker Image → Run workflow** 手动触发。
3. **配置镜像拉取权限（Public / Private）**：
   - **推荐设为 Public（免凭证拉取）**：打开仓库主页 → 右侧 **Packages** → 进入生成的镜像包 → **Package settings** → 页面底部 **Danger Zone → Change visibility** → 选择 **Public**。
   - **如果保持 Private**：在 GitHub 账号 **Settings → Developer settings → Personal access tokens (classic)** 创建一个带 `read:packages` 权限的 Token，随后在容器平台添加外部镜像仓库凭证（Registry：`ghcr.io`，Username：你的 GitHub 用户名，Password：该 Token）。

---

## 二、部署服务端与环境变量配置（Northflank / Scaleway）

服务端容器监听 `0.0.0.0:8080`，健康检查路径为 `/health`（正常返回 `HTTP 200` 及 `{"status": "ok"}`）。以下任选一个容器平台部署即可。

### 关键环境变量说明

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `DISABLE_WEB_UI` | `1`（默认开启隐藏） | 设为 `1` / `true` / `yes` 时隐藏网页端，访问 `/`、`/index.html`、`/hls.min.js` 直接返回空白 `404`，仅保留 `/health`、`/robots.txt` 以及供 App 调用的 `/api/*`、`/proxy/*`；设为 `0`（或显式设为空字符串）时开启网页版，便于浏览器调试。 |
| `APP_SECRET` | 空（不校验） | 接口访问暗号（如 `your-secret-token`）。配置非空值后，除 `/health` 与 `/robots.txt` 外的所有请求均需在 `User-Agent` 中携带 `HGClient/<APP_SECRET>`，否则服务端直接拦截并返回空白 `403`；`/health` 健康检查接口不受影响。 |
| `UPSTREAM` | `https://huangguoai.com` | 上游数据源站点地址。 |
| `IMG_CACHE_MB` | `24` | 解密后封面图的内存 LRU 缓存上限（单位 MB）。 |
| `HOST` / `PORT` | `0.0.0.0` / `8080` | 监听地址与端口（⚠️ **Scaleway 平台不要手动填写 `PORT`**，平台会自动注入）。 |

> 服务端已默认提供 `GET /robots.txt`（全站 `Disallow: /`），并在所有响应中统一附带 `X-Robots-Tag: noindex, nofollow, noarchive` 与 `X-Content-Type-Options: nosniff` 响应头，防止搜索引擎收录与 MIME 嗅探。

### 方案 A：Northflank（Sandbox 免费版）

1. 登录 [Northflank 控制台](https://app.northflank.com/)，创建一个 **Project**（计费方案选择免费 **Sandbox**）。
2. 在项目内点击 **Create new service** → 类型选择 **Deployment**：
   - **Deployment source**：选择 **External image**，**Image path** 填写：
     ```text
     ghcr.io/<你的GitHub用户名>/<仓库名>:latest
     ```
     （若镜像为 Private，需提前在 **Account Settings → Integrations → Container Registries** 添加 `ghcr.io` 凭证。）
3. **Resources（资源配置）**：
   - **最小配置**：`256 MB` 内存 / `0.1 vCPU`（`nf-compute-10`）。
   - **推荐配置**：`512 MB` 内存 / `0.2 vCPU`（`nf-compute-20`）。
4. **Networking（端口配置）**：
   - 添加端口：`Port` 填 `8080`，`Protocol` 选 `HTTP`，勾选 **Publicly expose this port**。
5. **Environment variables（环境变量）**：
   - 按需添加 `DISABLE_WEB_UI`（例如 `1` 关闭网页端，或 `0` 临时开启网页端）与 `APP_SECRET`（例如 `your-secret-token`，不校验可留空）。
6. **Health checks（健康检查，可选）**：
   - 添加 `Liveness` / `Readiness` 探针，类型选 `HTTP`，路径填 `/health`，端口填 `8080`。
7. 点击 **Create service** 等待状态变为 **Running**，打开默认域名 `/health` 返回 `{"status": "ok"}` 即部署成功。

### 方案 B：Scaleway Serverless Containers

1. 登录 [Scaleway 控制台](https://console.scaleway.com/)，进入 **Serverless → Containers**，点击 **Create namespace** 创建命名空间（如 `fr-par`）。
2. 点击 **Deploy container**：
   - **Container Registry**：选择 **External**，**Image URL** 填写 `ghcr.io/<你的GitHub用户名>/<仓库名>:latest`（Private 镜像需选择对应的 `ghcr.io` Secret）。
   - **Container name**：自定义名称（如 `hghub`）；**Port**：填写 `8080`。
   - **Resources & Scaling**：建议 `256 MB` / `140 mvCPU`（最小 `128 MB` / `70 mvCPU`），`Min scale` 设为 `0`（省额度）或 `1`（零冷启动），`Max scale` 设为 `1`。
   - **Environment variables**：按需添加 `DISABLE_WEB_UI` 与 `APP_SECRET`；⚠️ **千万不要手动添加 `PORT` 变量**。
3. 点击 **Deploy container**，待状态变为绿色 **Ready** 后访问 `<Endpoint>/health` 验证返回 `{"status": "ok"}`。

---

## 三、域名绑定与 Cloudflare 解析建议

1. **绑定自定义域名**：
   - **Northflank**：进入 Service → **Networking / Domains** → **Add custom domain**，填入你的域名（如 `https://your-domain.com` 对应的域名），按页面提示获取目标 CNAME 或验证记录。
   - **Scaleway**：进入容器详情页 → **Endpoints** → **Add endpoint**，填入域名并记录平台给出的目标 CNAME 地址。
2. **Cloudflare DNS 解析配置（重要建议）**：
   - 登录 [Cloudflare 控制台](https://dash.cloudflare.com/) → 进入域名 → **DNS → Records** → 添加 `CNAME` 记录指向容器平台目标域名。
   - **国内直连建议保持“仅 DNS（DNS only / 灰云）”**：关闭 Cloudflare 代理（灰云状态），让 App 与用户直接连接容器平台分配的域名与证书，可避免 Cloudflare 代理节点波动、地区阻断或质询对国内直连造成 `Failed to fetch` / 超时影响。
   - **若你仍决定开启代理（Proxied / 橙色云朵）**：
     - **SSL/TLS → Overview** 必须设为 **Full** 或 **Full (strict)**（切勿选 Flexible，以免重定向循环）。
     - 在 **Caching → Cache Rules** 为 `URI Path starts with /proxy/ts` 或 `/api/` 添加 **Bypass cache** 规则。
     - 如需在边缘配合 `APP_SECRET` 拦截，可在 **Security → WAF → Custom rules** 添加 `Hostname equals <你的域名>` 且 `User Agent does not contain <your-secret-token>` 时执行 **Block**（注意：开启 **Bot Fight Mode** 可能会误伤部分移动端直连流量，请结合实际网络环境决定是否开启）。

---

## 四、安卓 APK 云端一键打包（GitHub Actions）

安卓端通过 `.github/workflows/build-apk.yml` 在云端自动同步 `web/` 静态资源、编译 APK 并发布到 Releases，无需本地安装 Android Studio 或 JDK。

### 1. 配置 Repository Secrets（首次或更换配置时）

打开你的 GitHub 仓库页面，进入 **Settings → Secrets and variables → Actions → Repository secrets**，点击 **New repository secret** 添加以下配置：

| Secret 名称 | 是否必填 | 说明与示例 |
| --- | --- | --- |
| `HG_LINE1_URL` | 推荐配置 | 你的服务端 HTTPS 域名（如 `https://your-domain.com`，**末尾不要加 `/` 斜杠**）。未配置时将回退使用 `android/app/build.gradle` 中的默认值。 |
| `HG_APP_SECRET` | 按需配置 | 客户端暗号，需与服务端环境变量 `APP_SECRET` **完全一致**（如 `your-secret-token`）。若服务端未开启 `APP_SECRET`，留空或不添加即可。 |

### 2. 一键触发打包

1. 打开 GitHub 仓库顶部 **Actions**。
2. 左侧选择 **Build Android APK**。
3. 点击右侧 **Run workflow** 按钮即可**直接一键运行**（工作流已移除手动输入框弹窗，会自动读取上述 Repository Secrets）。
4. 等待约 1–3 分钟完成构建。

### 3. 下载安装产物

- **方式一：GitHub Releases 下载（推荐）**：
  - 构建成功后，工作流会自动在仓库右侧 **Releases** 生成以日期和运行号命名的发布版本（标签格式为 `apk-YYYYMMDD-<run_number>`），附件名为 `HGhub-apk-YYYYMMDD-<run_number>.apk`，直接下载安装即可。
- **方式二：Actions Artifacts 下载**：
  - 进入本次构建详情页底部 **Artifacts** 区域，下载 **`HGhub-apk`** 压缩包，解压后得到 `app-debug.apk`（已带调试签名，手机开启“允许安装未知来源应用”即可安装）。

---

## 五、安卓 App 核心特性与使用说明

1. **全屏播放手势操作**：
   - 在播放页点击视频全屏按钮进入全屏后，在屏幕中上部区域支持以下手势：
     - **上下滑动切换集数**：手指向上滑切换**下一集**，向下滑切换**上一集**。
     - **左右滑动切换短剧**：手指向左滑切换当前列表的**下一部短剧**，向右滑切换**上一部短剧**（切剧后自动从第 1 集起播，支持首页、分类、榜单、搜索、收藏及历史列表）。
   - **防误触与状态提示**：
     - 自动避让左右边缘 **`38dp`**（避免与安卓系统侧滑返回冲突）及底部 **`108dp`** 控制栏与进度条区域。
     - 滑动距离需超过 **`52dp`** 且主方向位移明显大于另一方向（`1.5` 倍以上）才触发。
     - 切集与切剧期间复用 `hls.js` 实例，**保持全屏不退出**，并在屏幕顶部短暂弹出原生轻提示（显示当前集数、新剧名，或在首集/末集/列表首尾时提示边界）。
2. **网络与离线资源优化**：
   - **默认直连**：App 冷启动默认关闭优选 IP（`prefIpEnabled = false`），直接走常规 HTTPS 请求；如确有需要，可在 App 内“我的 → 设置”手动开启优选 IP（下次启动生效）。
   - **本地内置 `hls.min.js`**：打包时已同步 `web/index.html` 与 `web/hls.min.js` 至安卓 `assets`，客户端会本地拦截 `/hls.min.js` 请求直接返回内置脚本，即使服务端设置 `DISABLE_WEB_UI=1` 且无外网 CDN 也能正常起播。
   - **禁用系统备份**：已配置 `android:allowBackup="false"`，防止卸载重装后系统自动恢复旧域名或旧缓存配置。
3. **升级安装提醒**：
   - 当你修改了后端域名（`HG_LINE1_URL`）或变更了暗号（`HG_APP_SECRET`）并重新云端打包后，**建议先卸载手机上的旧版 App，再安装新版 APK**，避免残留的本地状态干扰新配置。
