# HGhub Clone

HGhub Clone 是一个短剧点播与浏览应用，包含**轻量化服务端**（提供网页前端、上游接口反代、封面图解密及播放流代理）和**安卓客户端**（WebView 离线壳工程，支持云端一键构建 APK）。

---

## 一、推送代码并构建服务端 Docker 镜像

1. 在 GitHub 创建一个仓库，并将本项目完整推送到 `main` 或 `master` 分支：
   ```bash
   git init
   git add .
   git commit -m "init"
   git branch -M main
   git remote add origin https://github.com/<你的GitHub用户名>/<仓库名>.git
   git push -u origin main
   ```
2. 推送后，GitHub 会自动运行工作流 `.github/workflows/docker-publish.yml`，在云端构建 `linux/amd64` 架构的 Docker 镜像并推送到 GitHub Container Registry（`ghcr.io`）。
   - 如需手动触发构建：进入 GitHub 仓库页面的 **Actions** → 左侧选择 **Build and Push Docker Image** → 点击右侧 **Run workflow**。
3. 构建成功后，镜像地址为：
   ```text
   ghcr.io/<你的GitHub用户名>/<仓库名>:latest
   ```
   > **注意**：`ghcr.io` 仓库名必须全部小写（工作流已自动转换）。
4. **配置镜像拉取权限（Public / Private）**：
   - **推荐设为 Public（免凭证拉取）**：打开你的 GitHub 仓库主页 → 点击右侧栏 **Packages** → 点进刚生成的镜像包 → 右侧点击 **Package settings** → 滑到页面底部 **Danger Zone** → 点击 **Change visibility** → 选择 **Public** 并确认。
   - **如果必须保持 Private**：需在 GitHub 账号 **Settings → Developer settings → Personal access tokens (classic)** 创建一个带 `read:packages` 权限的 Token，之后在容器平台添加外部镜像仓库凭证（Registry: `ghcr.io`，Username: 你的 GitHub 用户名，Password: 该 Token）。

---

## 二、部署到免费容器平台

服务端容器监听 `0.0.0.0:8080`，健康检查路径为 `/health`。下面任选一个平台部署即可。

### 方案 A：Scaleway Serverless Containers

1. 登录 [Scaleway 控制台](https://console.scaleway.com/)，进入左侧 **Serverless → Containers**，点击 **Create namespace** 创建一个命名空间（区域可按网络情况选择，如 `fr-par`）。
2. 进入命名空间，点击 **Deploy container**：
   - **Container Registry**：选择 **External**，**Image URL** 填写：
     ```text
     ghcr.io/<你的GitHub用户名>/<仓库名>:latest
     ```
     （若镜像为 Private，在此处选择你提前配置好的 `ghcr.io` Secret。）
   - **Container name**：自定义英文名称（如 `hghub`）。
   - **Port**：填写 `8080`。
3. **Resources（资源配置）与 Scaling（扩缩容）**：
   - **最小配置**：`128 MB` 内存 / `70 mvCPU`（可运行，高并发加载封面时建议用推荐配置）。
   - **推荐配置**：`256 MB` 内存 / `140 mvCPU`（稳定流畅，仍在免费额度范围内）。
   - **Scaling**：
     - **Min scale**：`0`（无访问自动休眠以节省额度；如希望零冷启动延时可设为 `1`）
     - **Max scale**：`1`
4. **Environment variables（环境变量）**：
   - ⚠️ **重要提醒：千万不要手动添加或填写 `PORT` 环境变量！** Scaleway 平台会自动注入 `PORT` 并接管端口探测，手动填写 `PORT` 会导致容器启动失败或健康检查超时。
   - 其他变量无需额外设置（默认配置即可直接运行）。
5. 点击 **Deploy container**，等待状态变为绿色 **Ready**。点击生成的默认 Endpoint 链接并在末尾加上 `/health`，看到返回 `{"status": "ok"}` 即部署成功。

---

### 方案 B：Northflank（Sandbox 免费版）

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
5. **Health checks（健康检查，可选）**：
   - 添加 `Liveness` / `Readiness` 探针，类型选 `HTTP`，路径填 `/health`，端口填 `8080`。
6. 点击 **Create service** 等待状态变为 **Running**，通过页面生成的访问域名打开 `/health` 验证返回 `{"status": "ok"}`。

---

## 三、绑定域名与配置 Cloudflare CDN（全站 HTTPS）

接入 Cloudflare 可提供全站 HTTPS、隐藏容器平台原始域名，并利用边缘缓存加速静态脚本与解密后的封面图。

### 1. 绑定自定义域名（CNAME）

1. **在容器平台添加自定义域名**：
   - **Scaleway**：进入容器详情页 → **Endpoints** → **Add endpoint**，填入你的域名（如 `hg.example.com`），记下平台给出的目标 CNAME 地址（如 `xxxx.functions.fnc.fr-par.scw.cloud`）。
   - **Northflank**：进入 Service → **Networking / Domains** → **Add custom domain**，填入你的域名，按页面提示记下对应的目标域名或验证记录。
2. **在 Cloudflare 添加 DNS 解析**：
   - 登录 [Cloudflare 控制台](https://dash.cloudflare.com/) → 进入你的域名 → 左侧点击 **DNS → Records** → **Add record**。
   - **Type**：选择 `CNAME`
   - **Name**：填写子域名前缀（例如 `hg`）
   - **Target**：粘贴容器平台给出的目标域名
   - **Proxy status**：保持开启 **Proxied（橙色云朵）**，点击 **Save**。
   - 回到容器平台确认域名证书校验通过。

### 2. 配置 SSL/TLS 模式为 Full

1. 在 Cloudflare 域名控制台左侧点击 **SSL/TLS → Overview**。
2. 将加密模式设为 **Full**（或 **Full (strict)**）。
   > ⚠️ **切勿选择 Flexible**，否则会导致容器平台 HTTPS 重定向循环或 525/526 报错。

### 3. 配置 Cache Rules（对 `/proxy/ts` 和 `/api/*` 设为 Bypass Cache）

服务端默认已对 `/hls.min.js` 和 `/proxy/img` 下发 24 小时缓存头，为避免视频分片和动态接口被 Cloudflare 缓存或占用缓存配额，请添加如下缓存旁路规则：

1. 在 Cloudflare 域名控制台左侧点击 **Caching → Cache Rules** → 点击 **Create rule**。
2. **Rule name**：填写 `Bypass API and TS Proxy`。
3. **When incoming requests match...**：选择 **Custom filter expression**，添加两条 **OR** 条件：
   - 第一条：`Field` 选 **URI Path**，`Operator` 选 **starts with**，`Value` 填 `/proxy/ts`
   - 点击右侧 **Or**，添加第二条：`Field` 选 **URI Path**，`Operator` 选 **starts with**，`Value` 填 `/api/`
4. **Then...（Cache eligibility）**：选择 **Bypass cache**。
5. 点击 **Deploy** 保存并生效。

---

## 四、构建并安装安卓 APK

安卓端通过 GitHub Actions 云端编译，无需在本地安装 Android Studio 或 JDK。

### 方式一：永久修改默认域名（推荐）

1. 打开文件 `android/app/build.gradle`，找到第 21–23 行：
   ```kotlin
   buildConfigField("String", "LINE1_URL", "\"${project.findProperty("line1") ?: "https://your-domain.com"}\"")
   buildConfigField("String", "LINE2_URL", "\"${project.findProperty("line2") ?: ""}\"")
   buildConfigField("String", "LINE3_URL", "\"${project.findProperty("line3") ?: ""}\"")
   ```
2. 将 `LINE1_URL` 默认值中的 `https://your-domain.com` 替换为你的 Cloudflare HTTPS 域名（**不要加末尾斜杠**），如有备用域名可填入 `LINE2_URL` / `LINE3_URL`，例如：
   ```kotlin
   buildConfigField("String", "LINE1_URL", "\"${project.findProperty("line1") ?: "https://hg.example.com"}\"")
   buildConfigField("String", "LINE2_URL", "\"${project.findProperty("line2") ?: ""}\"")
   buildConfigField("String", "LINE3_URL", "\"${project.findProperty("line3") ?: ""}\"")
   ```
3. 提交并推送该修改到 GitHub。

### 方式二：在 GitHub Actions 页面临时指定域名并构建

1. 打开你的 GitHub 仓库页面，点击顶部 **Actions**。
2. 在左侧工作流列表中选择 **Build Android APK**（对应 `.github/workflows/build-apk.yml`）。
3. 点击右侧 **Run workflow** 下拉菜单：
   - 若已按“方式一”修改并提交了 `android/app/build.gradle`，三个输入框全部留空即可。
   - 若未修改代码，可在第一个输入框 **`主服务端地址`**（对应 `line1` 参数）中直接填入你的域名，例如 `https://hg.example.com`。
4. 点击绿色的 **Run workflow** 按钮，等待约 1–3 分钟完成构建。

### 下载与安装

1. 构建任务显示绿色对勾 ✅ 后，点击进入该次运行详情页。
2. 滚动到页面底部的 **Artifacts** 区域，点击 **`HGhub-apk`** 下载压缩包。
3. 解压得到 `app-debug.apk`（已包含调试签名，可直接安装），发送到安卓手机并允许“安装未知来源应用”即可安装使用。

---

## 五、安全加固（仅限 App 访问）

为彻底防止网页端被浏览器直接打开、被搜索引擎收录或被扫描器/爬虫滥用，服务端与客户端已内置“仅限 App 访问 + 防爬虫”双层防护（同时保留 `/health` 供容器平台探活，以及 `/robots.txt` 禁止收录）：

1. **配置服务端环境变量（Northflank / Scaleway）**：
   - 在容器平台的 **Environment variables** 中新增 `APP_SECRET=<自定义随机暗号>`（建议使用 16 位以上随机字母数字字符串，切勿泄露或硬编码进代码库）。
   - `DISABLE_WEB_UI` 默认为 `1`（开启状态）：访问 `/`、`/index.html`、`/hls.min.js` 会直接返回空白 `404`。如临时需要用浏览器调试网页端，可手动添加 `DISABLE_WEB_UI=0`（调试完成后请移除或改回 `1`）。
   - 配置 `APP_SECRET` 后，除 `/health` 与 `/robots.txt` 外，所有未在 `User-Agent` 中携带该暗号的请求都会被服务端直接拦截并返回空白 `403`。

2. **在 GitHub Actions 打包时注入一致的暗号**：
   - 进入 GitHub 仓库页面的 **Actions → Build Android APK → Run workflow**。
   - 在 **`app_secret`** 输入框中填入与服务端环境变量 `APP_SECRET` **完全一致**的暗号（留空则不注入）。
   - 编译完成后，客户端 WebView 与优选 IP 请求通道会自动在 `User-Agent` 末尾拼接 `HGClient/<APP_SECRET>`。

3. **在 Cloudflare 配置 WAF 双层拦截与机器人对抗**：
   - **WAF 自定义规则（边缘直接拦截）**：
     1. 进入 Cloudflare 域名控制台左侧 **Security → WAF → Custom rules** → 点击 **Create rule**。
     2. 添加两条 **AND** 条件：
        - 第一条：`Field` 选 **Hostname**，`Operator` 选 **equals**，`Value` 填你的域名（例如 `hg.example.com`）
        - 点击 **And**，添加第二条：`Field` 选 **User Agent**，`Operator` 选 **does not contain**，`Value` 填你的 `APP_SECRET` 暗号
     3. **Then take action...**：选择 **Block（阻止）**，点击 **Deploy** 保存生效。
   - **开启机器人对抗模式（Bot Fight Mode）**：
     - 进入 **Security → Bots**，开启 **Bot Fight Mode**，进一步拦截自动化爬虫与扫描流量。
