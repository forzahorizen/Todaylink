# TodayLink（FinalTask）前置软件安装操作文档

每一项固定三段：**① 装**（点哪个按钮、勾哪个选项、填什么值）、**② 验**（敲哪条命令、看到什么字样才算过）、**③ 出错**（报错原文长什么样、对应怎么处理）。命令一律整段复制，不要自己改符号。全文依据 TodayLink（FinalTask）**v1.5.7** 的 `docs/BUILDING.md`、`deploy/README.md`、`deploy/linux/DEPLOY.md` 与 `push/README.md` 整理，仓库 AGPL-3.0-only。

只讲前置工具，不讲部署本身——装完照第 5 节验证，再去仓库看部署文档。

> 网页交互版（可勾选进度、切换路线标签、一键下载自检脚本）：<https://dfwce.cn/?page_id=343>。
> 本文档是它的 GitHub 文字版，内容一致并修正了若干细节；勾选进度只保存在你浏览器本地，不会上传。

---

## 0. 操作顺序总览

先看你要走哪条，再照表里对应的入口动手。表里的文件名都在仓库根目录，路径按你自己放的位置替换。

| 路线 | 入口动作 | 做完的标志 |
|---|---|---|
| **A · Windows 本机** | 双击 `Deploy-FinalTask.cmd`；或双击 `FinalTask-Setup.cmd` 全自动补齐 | 浏览器打开 `http://127.0.0.1:8977`，操作台显示各项检测结果 |
| **B · Linux 服务器** | SSH 连上服务器 → 解压部署包 → `sudo bash install.sh --docker`（路线①推荐）或 `--direct`（路线②备用） | `curl -s http://127.0.0.1:8787/api/health` 返回带 `"timezone":"Asia/Shanghai"` 的 JSON |
| **C · 推送台** | 进 `push` 目录 → `cp .env.example .env` → `node server.mjs` | 终端打印监听 `127.0.0.1:18900`，浏览器带客户端证书能打开发布界面 |

先定服务端走哪条路，再定在哪部署。服务端只有两种运行方式：**Docker 容器（推荐）** 和 **Node.js 直接运行（备用）**，二选一，详见第 1 节。第 2 节是 Windows 本机要装的工具，第 3 节是 Linux 服务器要装的工具——两条路需要的工具不同，认准你走的那条再往下装。A 装的 Node/JDK/SDK/Docker 在服务器上要重装，两台机器是两套环境；C 是独立服务，Node 要 22.5 以上。

> **动手前先做这一件事**　云服务器的「安全组 / 防火墙」里先放行 **22 / 80 / 443** 三条 TCP 规则，来源填 `0.0.0.0/0`。22 千万别关，关了自己也登不进去。**8787 和 18443 不要放行到公网**，它们只在机器内部或 Nginx 后面。

---

## 1. 服务端两条路：先选好再动手

TodayLink 的服务端只有两种运行方式。**两条路互斥，选一条走到底**——工具清单、部署命令、管理后台入口都不一样，别混着装。

| 对比项 | 路线① Docker 容器（推荐） | 路线② Node.js 直接运行（备用） |
|---|---|---|
| 宿主需要装 | Docker Engine + Compose v2 就行，Node 在镜像里，宿主不用装 | Node.js 20/22 + npm + `python3 make g++`（编译原生模块 better-sqlite3 用） |
| install.sh 参数 | `sudo bash install.sh --docker` | `sudo bash install.sh --direct` |
| 管理后台 | 独立 HTTPS 端口 `https://127.0.0.1:18443/admin`，自签名证书 | 跟业务端口一起 `http://127.0.0.1:8787/admin`，仅本机回环 |
| 数据目录 | 挂在宿主 `server/data`，容器没了数据还在 | 直接写在 `server/data`，和 `.env` 一起备份 |
| 升级回滚 | 拉新镜像重启容器；出问题切回旧镜像，最省事 | 自己管 `node dist/index.js` 进程，升级要重新 `npm ci` + `npm run build` |
| 什么时候用它 | 默认走这条。正式用、长期跑、要求好维护 | Docker 装不上（老系统 / 无权限 / 资源紧张），或本机调试要直接改代码 |

**推荐 Docker，Node 作备用**　部署包里的 `install.sh` 默认是「Docker 优先、Node 兜底」：检测到 Docker 可用就走容器，否则自动回退到直接运行。想明确指定就带参数——`--docker` 强制容器，`--direct` 强制 Node。容器内镜像自带 Node 和依赖：路线① 走 B2，不用装 B3；路线② 走 B3，可以不装 B2。

选完运行方式，再看在哪部署——这是另一个维度，三条位置路线可以都做，也可以只做一条：

| 位置路线 | 什么情况走它 | 要装的项目 |
|---|---|---|
| **A · Windows 本机** | 只有一台 Windows 电脑，先在本地跑通，或要自己编译 APK | A1–A6；只跑服务端、不编译 APK 时 A2/A3 可跳过 |
| **B · Linux 服务器** | 有云服务器，要让手机在外网也能连，正式长期用 | B1 + B4–B6 都要；B2 / B3 按上面选的那条路装 |
| **C · 推送台** | 要把 APK / 鸿蒙安装包生成链接发给别人装 | C1–C3；自己用不到就整条跳过 |

网页版顶部标签按位置路线筛选，只看你走的那一条即可。「必需」= 不装后面跑不起来；「推荐」= 不装也能凑合；「可选」= 特定功能才用。

---

## 2. 路线 A · Windows 本机

两个一键入口，二选一：可视化操作台 `Deploy-FinalTask.cmd` 打开 `http://127.0.0.1:8977`，逐项点按钮，适合第一次用；全自动脚本 `FinalTask-Setup.cmd` 一路跑完。两者都只监听本机。

本机也要先选运行方式：操作台「服务端」页里，运行模式选 **Docker 容器（推荐）** 或 **直接运行（Node.js，备用）**。走 Docker 时服务端不用宿主 Node，但操作台自己是 Node 写的，所以 A1 仍要装。两条路的后台入口不同：Docker 是 `https://127.0.0.1:18443/admin`（自签名证书，浏览器点「高级 → 继续前往」），Node 是 `http://127.0.0.1:8787/admin`。

全自动脚本支持指定模式，排查时很好用——先 `-Mode check` 看它检测到哪些 SDK，缺什么再用 `-Mode sdk` 只补 SDK，最后 `-Mode all` 全套：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\Setup-FinalTask.ps1 -Mode check
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\Setup-FinalTask.ps1 -Mode sdk
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\Setup-FinalTask.ps1 -Mode all
```

它把运行时文件放在 `.runtime\`，密钥和证书不会提交进源码包。手动装下面各项的意义是：出问题时你知道坏在哪一环。

### A1　Node.js 22 LTS　必需

**① 装**

- 打开 Node.js 中文下载页，点左侧 LTS 下面的 Windows 安装包（`.msi`）64-bit。下载慢就到国内镜像进 `v22.x.x/` 目录找 `node-v22.x.x-x64.msi`。
- 双击 msi → Next → 勾选接受协议 → Next → Next（安装路径保持默认）→ Next（功能页保持默认）→ 到 Tools for Native Modules 页两项都保持勾选 → Next → Install → 系统弹窗点「是」→ 进度走完点 Finish。
- 关掉所有已打开的 PowerShell / CMD 窗口，重新打开一个。不重开的话新装的 PATH 不生效，下一步必报「无法识别」。

**② 验**　在新开的 PowerShell 里逐行敲，每行一次回车：

```powershell
node -v
npm -v
npm config set registry https://registry.npmmirror.com   # 可选：国内加速
npm config get registry
```

通过标准：依次输出 `v22.x.x`（`v20.x.x` 也支持）、`10.x.x`、`https://registry.npmmirror.com`。数字不完全一致没关系，前缀对就行。

**③ 出错**　报「node 不是内部或外部命令」或「无法将 node 识别为 cmdlet」：先重开终端 → 还不行重启电脑 → 仍不行就重跑 msi，选 Change，把 Add to PATH 勾上再装一遍。

### A2　JDK 17　必需 · 仅构建 APK 时

**① 装**

- 打开 Temurin 17 下载页，四个下拉依次选 Version 17 / Operating System: Windows / Architecture: x64 / Package Type: JDK，点 `.msi` 那行的 Download。别下成 JRE 或 21。
- 双击 msi → Next → 到组件选择页，把 **Set JAVA_HOME variable**、**Add to PATH**、**JavaSoft registry keys** 三项都设成「将安装到本地硬盘」（默认可能只勾一部分）→ Next → Install → 系统弹窗点「是」→ Finish。
- 重开 PowerShell。

**② 验**

```powershell
java -version
echo $env:JAVA_HOME
where.exe java
```

通过标准：第一行含 `openjdk version "17.0.x"`；第二行是类似 `C:\Program Files\Eclipse Adoptium\jdk-17...` 的路径；第三条第一条命中 `jdk-17...\bin\java.exe`。注意第一行必须是 17，出现 1.8 或 21 就是版本不对。

**③ 出错**　装了多个 JDK 时以 `where.exe java` 的第一条为准。命中旧版本就去「系统属性 → 环境变量 → Path」把旧的 Java 路径删掉，或把 `%JAVA_HOME%\bin` 上移到最前；`where.exe java` 找不到就重跑安装包选 Change 勾上 Add to PATH。

### A3　Android SDK 34 + Build-Tools　必需 · 仅构建 APK 时

**① 装**

- 下载 Android Studio 的 exe → 双击 → Next → 组件页按需勾 Android Virtual Device（要用模拟器才勾）→ 安装路径改成纯英文无空格，如 `D:\Android\Studio` → Install → Finish。
- 首次启动：选 Do not import settings → OK → 同意许可协议 → 等首次 SDK 下载完 → Finish。
- 菜单 Tools → SDK Manager（或右上角 More Actions → SDK Manager）→ **SDK Platforms** 标签 → 勾 **Android 14 (API level 34)** → Apply → 弹窗勾 Accept → Next → 等下载 → Finish。
- 同一窗口切到 **SDK Tools** 标签 → 勾 **Android SDK Build-Tools 34**、**Android SDK Platform-Tools**（含 adb，别漏）→ Apply → Accept → Next → Finish。
- 进仓库的 `android-app` 目录，把示例配置复制一份：`copy local.properties.example local.properties`。用记事本打开 `local.properties`，写成下面这样，**反斜杠必须写两遍**，路径换成你自己的 SDK 路径：

```properties
sdk.dir=D:\\Android\\Sdk
```

> **别漏这一步**　`local.properties` 只放你本机的 SDK 路径，不要提交到 Git。想省事就走全自动脚本的 `-Mode sdk`，它会把 SDK 补到 `.runtime\sdk`，此时 `sdk.dir` 也要指向实际 SDK 位置。

**② 验**　下面两条用 CMD 执行（PowerShell 写法见括号内）；第三条在 `android-app` 目录执行：

```bat
dir D:\Android\Sdk\platforms
dir D:\Android\Sdk\build-tools
cd /d <仓库目录>\android-app
.\gradlew assembleDebug
```

```powershell
# PowerShell 等价写法：dir "$env:LOCALAPPDATA\Android\Sdk\platforms"（如果你用的是默认 SDK 路径）
```

通过标准：第一个列表里有 `android-34`；第二个里有 `34.0.0` 之类；最后一条打印 `BUILD SUCCESSFUL`，产物在 `android-app\app\build\outputs\apk\debug\app-debug.apk`。Gradle 8.7 由仓库 wrapper 自带，不用单独装。

**③ 出错**　报 `SDK location not found` → `local.properties` 路径写错或反斜杠没双写；报 `Could not determine java version` → 回 A2 确认 `java -version` 是 17；提示找不到 gradlew → 先 `cd android-app`，PowerShell 下要写 `.\gradlew`。

### A4　Docker Desktop　可选 · 推荐

**① 装**

- 下载 Docker Desktop for Windows → 双击 → 保持 Use WSL 2 instead of Hyper-V 默认勾选 → OK → 等安装 → 重启电脑。
- 重启后从开始菜单打开 Docker Desktop，等右上角状态不再转圈、显示 Running（首次 1–2 分钟）。
- 若弹窗提示 WSL 未装好，用管理员身份打开 PowerShell 执行 `wsl --install`，重启后再开 Docker Desktop。

**② 验**

```powershell
docker --version
docker compose version
docker run hello-world
```

通过标准：第一条 `Docker version 27.x.x`，第二条 `Docker Compose version v2.x.x`，第三条打印 `Hello from Docker!`。不装 Docker 也能用——操作台会回退到备用路线②（`npm ci` + `npm run build` + `node dist/index.js`），但升级回滚不如容器省事。

**③ 出错**　报 `Cannot connect to the Docker daemon` → 先把 Docker Desktop 打开等它 Running；报 `WSL 2 installation is incomplete` → 管理员 PowerShell 跑 `wsl --update` 后重启。

### A5　Git　推荐

**① 装**

- 下载 64-bit Git for Windows Setup → 双击 → 一路 Next。其中 Adjusting your PATH environment 页保持默认的 Git from the command line and also from 3rd-party software，别选「仅 Git Bash」→ Install → Finish。
- 重开 PowerShell，进一个纯英文无空格的目录再 clone。

**② 验**

```powershell
git --version
cd D:\
git clone https://github.com/forzahorizen/Todaylink.git
cd Todaylink
dir
```

通过标准：第一条 `git version 2.x.x`；最后 `dir` 能看到 `server`、`android-app`、`admin`、`push`、`deploy` 几个目录。

**③ 出错**　clone 卡住或反复失败就别折腾：到仓库页面点 Code → Download ZIP，下载解压效果一样，只是以后更新要重新下一遍。报 `fatal: not a git repository` 是因为还没 `cd` 进仓库目录。

### A6　高德地图 Key　可选

**① 申请并填入**

- 登录高德开放平台 → 控制台 → 应用管理 → 我的应用 → 创建新应用（名称随便填，类型选「其他」）。
- 点应用名 → 添加 Key → 服务平台选 **Android 平台** → 填 Key 名称 → PackageName 填 `com.todaylink.app` → 填签名 SHA-1。Debug 包在 PowerShell 里执行下面那条取，复制输出中 `SHA1:` 后面那串；Release 包换成你自己的 keystore 路径和密码 → 提交 → 复制生成的 Key，这是 `AMAP_KEY`。

```powershell
keytool -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -alias androiddebugkey -storepass android -keypass android
```

- 再点一次添加 Key → 服务平台选 **Web 服务** → 提交 → 复制，这是 `AMAP_WEB_KEY`，用于坐标转地址文字。
- 把两个值写进 `android-app\local.properties`，和 `sdk.dir` 同一个文件：

```properties
sdk.dir=D:\\Android\\Sdk
AMAP_KEY=你的Android平台Key
AMAP_WEB_KEY=你的Web服务Key
```

也可以构建时用参数传，不改文件：`.\gradlew assembleDebug -PAMAP_KEY=... -PAMAP_WEB_KEY=...`。两把 Key 的平台不能对调，Android Key 填进 Web 服务会调不通。

**② 验**　构建完在 `android-app` 目录执行（`aapt2` 不在 PATH 时用 SDK 里的完整路径）：

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\34.0.0\aapt2.exe" dump permissions app\build\outputs\apk\debug\app-debug.apk | findstr LOCATION
```

通过标准：填了 Key 重新构建后，这条应输出 `ACCESS_FINE_LOCATION` 之类的权限行，说明打出了完整地图包。什么都没输出也是正常的——那表示没填 Key，构建的是轻量包：无定位权限、无地图页和轨迹时间线，聊天/相册/报告/设备状态/设置/通知都保留。

**③ 出错**　地图一直加载失败 → SHA-1 和签名证书对不上，重新核对 debug 或 release keystore 的指纹；完整包构建不出来 → 确认 `AMAP_KEY` 是 Android 平台那把。

---

## 3. 路线 B · Linux 服务器

系统选 Ubuntu 22.04+ 或 Debian 12+，2 核 2G 起、磁盘 ≥ 10GB。顺序是：B1 系统检查 → B2 / B3 二选一（Docker 推荐 / Node 备用）→ B4 命令行工具 → B5 域名证书 → B6 防火墙。B4–B6 两条路都要做。

> **B2 和 B3 是两条互斥的路**　走路线① Docker：只装 B2，跳过 B3——Node 和依赖都在容器镜像里，宿主不用装。走路线② Node 直接运行：跳过 B2，做 B3——但要额外装 `python3 make g++` 编译原生模块。部署时分别用 `--docker` 和 `--direct` 指定；不带参数则 Docker 优先、Node 兜底。

### B1　系统与端口检查　必需

**① 操作**

- SSH 连上服务器：Windows 用 PuTTY 或 Windows 终端，Mac/Linux 开终端执行 `ssh root@你的服务器IP`（用户名按实际，Ubuntu 常见是 `ubuntu`）。
- 云厂商控制台 → 安全组 / 防火墙 → 添加规则 → 放行 **22 / 80 / 443** 的 TCP，来源 `0.0.0.0/0`。22 不能关。
- 执行下面三条。

```bash
cat /etc/os-release | head -2
timedatectl | grep -i "time zone"
df -h /
```

**② 通过标准**：第一条出现 Ubuntu 22.04.x LTS 或 Debian GNU/Linux 12；第二条有时区输出即可（部署脚本会自动设成 `Asia/Shanghai`）；第三条根分区可用空间 ≥ 10G。

**③ 出错**　SSH 报 `Connection refused` 或超时 → 先查安全组有没有放行 22、实例是不是运行中；报 `Permission denied` → 用户名或密钥不对，回云控制台检查登录方式。

### B2　路线① Docker 容器（推荐）　推荐

装 Docker Engine + Compose v2，服务端跑在容器里，镜像自带 Node，宿主不用装 Node。部署时用 `sudo bash install.sh --docker` 强制走这条。

**① 装**　一条一条执行，第一条要跑几分钟，中途别关窗口：

```bash
curl -fsSL https://get.docker.com | sudo sh
sudo systemctl enable --now docker
docker --version && docker compose version
sudo docker run hello-world
```

国内服务器第一条慢或失败，换成阿里云镜像的装法：

```bash
curl -fsSL https://get.docker.com | sudo sh -s -- --mirror Aliyun
```

**② 通过标准**：第三条输出 `Docker version 2x.x.x` 和 `Docker Compose version v2.x.x`；第四条打印 `Hello from Docker!`。容器名 `todaylink-server`，数据挂在宿主 `server/data`，管理后台挂在 `admin/`。

**③ 出错**　报 `permission denied while trying to connect to the Docker daemon socket` → 执行 `sudo usermod -aG docker $USER`，退出 SSH 重新连；拉镜像超时 → 配 `/etc/docker/daemon.json` 的 `registry-mirrors` 后 `sudo systemctl restart docker`。

### B3　路线② Node.js 直接运行（备用）　备用

Docker 装不上时的兜底路线。部署时用 `sudo bash install.sh --direct` 强制走这条。后端用了原生模块 `better-sqlite3`，所以除了 Node 本身，还得装编译工具链，否则 `npm ci` 会失败。

**① 装**　走这条才执行，Docker 路线请跳过：

```bash
curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -
sudo apt-get install -y nodejs python3 make g++
node -v && npm -v
npm config set registry https://registry.npmmirror.com
npm config get registry
```

`python3 make g++` 三样是 `better-sqlite3` 现场编译必需的；`install.sh` 的报错里也会提示这条命令。

**② 通过标准**：`v22.x.x`（或 `v20.x.x`）、`10.x.x`、最后一行输出 `https://registry.npmmirror.com`，且上面三样编译工具都能用 `command -v` 找到。版本必须是 20 或 22，别装 18 或 23。这条路的后台入口是 `http://127.0.0.1:8787/admin`（跟业务端口同一个），不是 Docker 路线的 18443。

**③ 出错**　报 `npm ci` 失败或 `better-sqlite3` 编译错误 → 回上面把 `python3 make g++` 补装；报 `E: Unable to locate package nodejs` → 第一条 setup 脚本没跑成功，单独重跑一次再看第二条；版本不对 → `sudo apt-get remove -y nodejs` 后从第一条重来。注意 `sudo -E` 里的 `-E` 不能省。

### B4　基础命令行工具　必需

**① 装**　部署包是 `.tar.gz` 要用 tar 解；校验用 `sha256sum`（系统自带）；管理后台证书用 openssl；拉源码用 git；下载用 curl。缺一个安装脚本就会中途断：

```bash
sudo apt-get update
sudo apt-get install -y curl tar openssl git ca-certificates
curl --version | head -1
tar --version | head -1
openssl version
git --version
```

**② 通过标准**：后四条各输出一行版本号，没有任何「未找到命令」。

**③ 出错**　报 `Could not get lock /var/lib/dpkg/lock-frontend` → 有别的 apt 在跑，等一两分钟重试，不要强杀进程；报 404 → 先单独执行 `sudo apt-get update`。

### B5　域名 + Nginx + HTTPS　推荐 · 正式使用必做

**① 操作**

- 域名服务商控制台 → 解析记录 → 添加记录 → 类型 A → 主机记录填 `app`（或其他子域名）→ 记录值填服务器公网 IP → 保存。等 5–10 分钟生效。
- 装 Nginx 和证书工具，然后申请证书，邮箱和条款按提示填，最后那个「是否将 HTTP 自动跳转 HTTPS」选 2：

```bash
dig +short app.example.com || getent hosts app.example.com
sudo apt-get install -y nginx certbot python3-certbot-nginx
sudo certbot --nginx -d app.example.com
```

- 配反向代理：编辑 `/etc/nginx/sites-available/app.example.com`（certbot 已经建好这个文件），在 `server` 块里加下面四段。这是示例，以仓库 `deploy/linux/DEPLOY.md` 为准：

```nginx
# App API
location /api/ {
    proxy_pass http://127.0.0.1:8787;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
}

# 实时通道 WebSocket
location /ws {
    proxy_pass http://127.0.0.1:8787;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_read_timeout 3600s;
}

# 管理后台页面
location /admin {
    proxy_pass https://127.0.0.1:18443;
    proxy_ssl_verify off;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
}

# 管理后台接口（必须跟 /admin 一起转到 18443，否则会落到 8787 返回 404）
location /api/admin {
    proxy_pass https://127.0.0.1:18443;
    proxy_ssl_verify off;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
}
```

```bash
sudo nginx -t && sudo systemctl reload nginx
```

> **两个容易漏的开关**
> 1. 服务端 `.env` 里把 `TRUST_PROXY=1`（`install.sh` 生成的默认是 `0`），然后 `bash manage.sh restart`（Docker 模式重启容器）。不设的话，经反代后服务端拿不到真实客户端 IP，登录限流与协议判断会不准。
> 2. 走 `--direct` 直接运行模式时，后台入口是 `http://127.0.0.1:8787/admin`（与 API 同端口），没有 18443；上面 `/admin` 与 `/api/admin` 两段应改指 `http://127.0.0.1:8787`。
>
> **18443 不要放行到公网**　管理后台默认只绑 `127.0.0.1`，这是故意的。要访问就走 SSH 隧道（`ssh -L 18443:127.0.0.1:18443 用户@服务器` 后打开 `https://127.0.0.1:18443/admin`），或者上面这样的反向代理再加访问控制（Nginx Basic Auth / IP 白名单）。别在安全组里把 18443 开放给 `0.0.0.0/0`。

**② 通过标准**：`dig`/`getent` 返回服务器 IP；`nginx -t` 输出 `syntax is ok` 和 `test is successful`；`curl -I https://app.example.com` 返回 `HTTP/2 200` 或 301/302；`curl -s https://app.example.com/api/health` 返回含 `"ok":true` 的 JSON。

**③ 出错**　certbot 报 `Challenge failed (connection timed out)` → 检查 80 端口是否放行、DNS 是否生效、域名有没有开 CDN 代理（需设成灰云/DNS only）；`nginx -t` 报未知指令 → `python3-certbot-nginx` 没装全，回第 2 步重装；管理后台打开后接口全 404 → 漏了 `/api/admin` 那段反代。

### B6　防火墙与端口放行　必需

**① 操作**　顺序不能反：先放行 22，再 enable。否则会把自己锁在门外。

```bash
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
sudo ufw status numbered
ss -lntp | grep -E ":(8787|18443)\b"
curl -s http://127.0.0.1:8787/api/health
```

**② 通过标准**：`ufw status numbered` 里 22/80/443 都是 ALLOW；`ss` 显示 8787 只监听在 `127.0.0.1:8787`，Docker 模式下还会有 `127.0.0.1:18443`（`--direct` 模式只有 8787）；最后一条返回 JSON，含 `"ok":true` 和 `"timezone":"Asia/Shanghai"`。8787 不要直接放行公网，藏在 Nginx 后面，外面只看到 443。

**③ 出错**　执行 `ufw enable` 后 SSH 断连 → 用云厂商的 VNC / 救援终端登录，执行 `sudo ufw disable`，确认 22 已放行再重新 enable；最后一条没返回 JSON 是因为服务端还没部署，那是下一步的事，不是这一项装漏了。

---

## 4. 路线 C · 推送台（可选）

只有要把 APK / 鸿蒙安装包生成链接发给别人装时才做这条。它是独立 Node 服务，默认监听 `127.0.0.1:18900`（`push/.env` 的 `PORT` 可改），生产环境必须放在带客户端证书校验（mTLS）的 TLS 反向代理后面。私钥、证书和 `allowed.json` 都别放进源码目录。

### C1　Node.js 22.5+　必需

**① 操作**　A1 或 B3 装的版本不够就升级到 22.5 以上：

```bash
node -v
curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -
sudo apt-get install -y nodejs
node -v
```

**② 通过标准**：输出 `v22.5.0` 或更高，如 `v22.13.1`。低于 22.5 不要往下走——推送台使用了 Node 22.5+ 才内置的 `node:sqlite` 模块（`DatabaseSync`）记录上传数据。

**③ 出错**　升级后版本没变 → 系统 PATH 里还有旧 Node，`which node` 看命中位置，或用 `hash -r` 刷新后重查。

### C2　TLS 反向代理与 mTLS 证书　必需 · 最容易装错

**① 操作**　服务端证书用 B5 的 certbot 那张；下面另建一个自己的小型 CA，签发客户端证书给发布设备。在服务器上逐条执行：

```bash
sudo mkdir -p /etc/nginx/certs && cd /etc/nginx/certs
sudo openssl genrsa -out ca.key 4096
sudo openssl req -x509 -new -nodes -key ca.key -sha256 -days 3650 -out ca.crt -subj "/CN=TodayLink CA"
sudo openssl genrsa -out client.key 2048
sudo openssl req -new -key client.key -out client.csr -subj "/CN=publisher"
sudo openssl x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out client.crt -days 365 -sha256
sudo openssl pkcs12 -export -out publisher.p12 -inkey client.key -in client.crt -certfile ca.crt
sudo chmod 600 /etc/nginx/certs/*.key
```

把生成的 `publisher.p12` 用安全渠道拷到发布设备，导入时填导出时设的密码。

Nginx 的 TLS server 块里加（注意：**必须把证书校验结果与证书内容通过请求头注入给推送台**，只写 `ssl_verify_client on` 推送台仍然认不出你）：

```nginx
ssl_client_certificate /etc/nginx/certs/ca.crt;
ssl_verify_client on;
proxy_pass http://127.0.0.1:18900;
proxy_set_header X-Client-Verify $ssl_client_verify;
proxy_set_header X-Client-Fingerprint $ssl_client_fingerprint;
proxy_set_header X-Client-Cert $ssl_client_escaped_cert;
proxy_set_header X-Client-DN $ssl_client_s_dn;
```

再把允许发布的账号或设备写进 `allowed.json`，放在源码目录外（例如 `/etc/todaylink/allowed.json`）。键是**客户端证书的 SHA-256 指纹（小写、去掉冒号）**，值是显示名称，没在名单里的即使有证书也发不了。取指纹：

```bash
openssl x509 -in /etc/nginx/certs/client.crt -noout -fingerprint -sha256 | sed 's/^.*=//; s/://g' | tr 'A-Z' 'a-z'
```

```json
{
  "<上一条命令输出的 64 位指纹>": "publisher"
}
```

**② 通过标准**　`sudo nginx -t` 输出 `syntax is ok`；浏览器不带证书访问报 400 或 495（这是正确的，说明拦截生效）；导入 `publisher.p12` 后才能打开页面。

**③ 出错**　带证书仍报 `400 The SSL certificate error` → 客户端证书不是这把 CA 签的或已过期，回上面重签；不带证书也能打开 → `ssl_verify_client on` 没生效，检查配置在哪个 server 块里；带证书打开但提示未授权 / 401 → 检查三条 `X-Client-*` 请求头有没有写、`allowed.json` 里的指纹是不是 SHA-256 小写无冒号格式。

### C3　推送台配置与启动　推荐

**① 操作**　按顺序执行，`nano` 那步按 `.env.example` 改成你自己的目录、域名与密钥，Ctrl+O 保存、Ctrl+X 退出：

```bash
cd push
cp .env.example .env
nano .env
npm ci
node server.mjs
```

**② 通过标准**：终端打印 `[tlpush] listening on http://127.0.0.1:18900`；本机执行 `curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:18900/` 能连上（返回 401/403 属正常，因为没带客户端证书头）；通过 C2 配好的 HTTPS 域名、带客户端证书能打开发布界面，看到 Android / 鸿蒙两个发布入口。细项见仓库 `push/README.md`。

**③ 出错**　报 `EADDRINUSE` → 18900 被占（或你在 `.env` 里改过端口），执行 `ss -lntp | grep 18900` 找出来停掉；报找不到 `.env` → `cp` 那步没执行或不在 `push` 目录里；启动报 `Cannot find module 'node:sqlite'` → Node 版本低于 22.5，回 C1。

---

## 5. 装完怎么确认

最省事：在网页版顶部工具条点「下载 Windows 自检脚本」或「下载 Linux 自检脚本」；GitHub 版本可直接用第 8 节附录的源码，分别保存为 `check-env.ps1` / `check-env.sh`（Windows 脚本含中文，**保存为 UTF-8 with BOM**，否则 Windows PowerShell 5.1 会乱码报错；网页版下载的脚本已自动带 BOM）。脚本只读，不装东西也不改文件。

Windows 用下面这条跑（双击 `.ps1` 若提示「禁止运行脚本」就用这条，`-ExecutionPolicy Bypass` 只对本次进程生效，不改系统设置）；Linux 执行 `bash check-env.sh`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\check-env.ps1
```

```bash
bash check-env.sh
```

想一次看全：Linux Docker 路线把下面整段粘进去跑一遍，每条都会输出版本或路径：

```bash
node -v; docker --version; docker compose version; curl --version | head -1; tar --version | head -1; openssl version; git --version; timedatectl show -p Timezone --value
```

**怎么读结果**：脚本把两条路的依赖都列出来检测，但「缺失」不等于「装错」——走路线① Docker 时 Node.js 缺失是正常的（容器自带），走路线② Node 时 Docker 缺失也正常；不构建 APK 时 JDK / SDK 缺失同样正常。只看你选的那条路对应的项。

---

## 6. 版本与端口速查

| 软件 | 要求 |
|---|---|
| Node.js（路线② / 部署台） | 20.x 或 22.x LTS，推荐 22。路线① Docker 不需要宿主装（镜像自带）；本机部署台自己要用 Node，所以 A1 仍必装 |
| 编译工具链（路线②） | `python3 make g++`，编译原生模块 better-sqlite3 用；Docker 路线不需要 |
| Node.js（推送台） | 22.5+（需要内置 `node:sqlite`） |
| JDK（Android 构建） | 17（Gradle 8.7 要求） |
| Android SDK | Platform 34 + Build-Tools 34.x；minSdk 26 / targetSdk 34 |
| Gradle | 8.7（仓库 wrapper 自带，不用手动装） |
| Docker（推荐） | Docker Engine + Compose v2；容器方式跑服务端时只装它即可 |
| 高德 Key（可选） | 不填 = 自动构建无地图 / 无定位权限的轻量包 |
| 服务器建议配置 | 2 核 2G 起、磁盘 ≥ 10GB，Ubuntu 22.04+ / Debian 12+ |

| 端口 | 用途 |
|---|---|
| 8787 | 服务端 App API，`/api/health` 做健康检查；WebSocket 在 `/ws` |
| 18443 | 管理后台 HTTPS，默认只绑 127.0.0.1（Docker 模式；直接运行模式后台与 API 共用 8787） |
| 8977 | 本地可视化部署平台，只监听 127.0.0.1 |
| 18900 | 推送台默认端口，只监听 127.0.0.1，前面必须挂 mTLS 反向代理 |
| 公网放行 | 安全组只放行 22 / 80 / 443；8787 走 Nginx 反代，不裸露 |

时区是硬约定：镜像和服务端进程都钉在 `Asia/Shanghai`（UTC+8），`/api/health` 会返回 `timezone: "Asia/Shanghai"`。重新打包时别删掉这层，否则按天统计会错位。

---

## 7. 报错速查

按报错原文找，直接跳到对应那一项重做那一步。不要在没定位到哪一环时把全部卸载重来。

| 报错原文 | 出处 | 怎么处理 |
|---|---|---|
| `'node' 不是内部或外部命令` / 无法识别为 cmdlet | A1 | 重开终端 → 重启电脑 → 重跑 msi 选 Change 勾 Add to PATH |
| `openjdk version "1.8..."` 或 21 | A2 | `where.exe java` 看命中顺序，把旧路径从 Path 里删掉，`%JAVA_HOME%\bin` 上移 |
| `SDK location not found` | A3 | 检查 `local.properties` 的 `sdk.dir`，反斜杠要写两遍 |
| `Could not determine java version` | A3 | 回 A2 确认 JDK 是 17，Gradle 8.7 不认别的版本 |
| `Cannot connect to the Docker daemon` | A4 | 先把 Docker Desktop 打开，等状态变 Running |
| `Challenge failed (connection timed out)` | B5 | 查 80 是否放行、DNS 是否生效、域名是否开着 CDN 代理 |
| 管理后台页面能开但接口全 404 | B5 | 补 `/api/admin` 反向代理段，与 `/admin` 一起转到 18443 |
| `Could not get lock /var/lib/dpkg/lock-frontend` | B4 | 等一两分钟重试，别强杀 apt 进程 |
| `permission denied ... Docker daemon socket` | B2 | `sudo usermod -aG docker $USER`，退出 SSH 重连；还不行就改走备用路线 B3 |
| `npm ci` 失败 / `better-sqlite3` 编译报错 | B3 | 补装 `python3 make g++` 后重试；补不上就换路线① Docker |
| `Cannot find module 'node:sqlite'` | C1/C3 | 推送台需要 Node 22.5+，升级后重试 |
| `400 The SSL certificate error` | C2 | 客户端证书不是这把 CA 签的或已过期，重签 `publisher.p12` |
| 带证书访问推送台仍提示未授权 | C2 | 检查 Nginx 是否注入 `X-Client-Verify` / `X-Client-Cert` 等请求头，以及 `allowed.json` 的 SHA-256 指纹格式 |
| `EADDRINUSE` 18900 端口 | C3 | `ss -lntp \| grep 18900` 找出占用进程并停掉 |

**自检里 Node 或 Docker 显示「缺失」？** 先看自己走的哪条路线：纯 Docker 部署时 Node 缺失正常；不构建 APK 时 JDK / SDK 缺失正常。脚本是逐项检测，不是「必须全绿」。

**工具要花钱吗？** 全部免费。Node.js、Temurin JDK、Android SDK、Docker Desktop 个人使用、Nginx、certbot 证书都不收费；高德 Key 有免费额度，不填也能构建。

**进度会传走吗？** 不会。网页版的勾选只存在当前浏览器的 localStorage，换浏览器或清站点数据会重置，没有账号也不上传。

---

## 8. 附录：自检脚本源码

### Windows · check-env.ps1

> 保存为 **UTF-8 with BOM** 编码（记事本：另存为 → 编码选「带有 BOM 的 UTF-8」），首行 BOM 不可少。

```powershell
# TodayLink 前置环境自检（Windows PowerShell，只读检测，不安装任何软件）
# 用法：powershell -NoProfile -ExecutionPolicy Bypass -File .\check-env.ps1
$ErrorActionPreference = "SilentlyContinue"
$pass = 0; $fail = 0
function Ok($name, $detail) { $script:pass++; $detail = ("" + $detail) -replace "\s+", " "; Write-Host ("[通过] " + $name + "  " + $detail) -ForegroundColor Green }
function Bad($name, $hint) { $script:fail++; Write-Host ("[缺失] " + $name + "  " + $hint) -ForegroundColor Yellow }
Write-Host "=== TodayLink 前置环境自检（Windows）===" -ForegroundColor Cyan
$out = (& cmd /c "node -v" 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -eq 0 -and $out -match "^v(20|22)\.") { Ok "Node.js 20/22 LTS" $out } else { Bad "Node.js 20/22 LTS" "请安装 Node.js 22 LTS：https://nodejs.org/zh-cn/download" }
$out = (& cmd /c "npm -v" 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -eq 0 -and $out -match "^\d+\.") { Ok "npm" $out } else { Bad "npm" "npm 随 Node.js 一起安装，请重装 Node.js" }
$out = (& cmd /c "java -version" 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -eq 0 -and $out -match "17\.") { Ok "JDK 17" (($out -split "`r?`n")[0]) } else { Bad "JDK 17" "请安装 Temurin JDK 17：https://adoptium.net/zh-CN/temurin/releases/?version=17" }
$sdk = $null
foreach ($p in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk"))) { if ($p -and (Test-Path (Join-Path $p "platforms\android-34"))) { $sdk = $p; break } }
if ($sdk) { Ok "Android SDK 34" $sdk } else { Bad "Android SDK 34" "未找到 platforms\android-34，可让 FinalTask-Setup.cmd 自动补齐" }
$out = (& cmd /c "docker --version" 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -eq 0 -and $out -match "Docker") { Ok "Docker（可选）" $out } else { Bad "Docker（可选）" "未安装 Docker，可改用 Node 直接运行模式" }
$out = (& cmd /c "git --version" 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -eq 0 -and $out -match "git version") { Ok "Git（推荐）" $out } else { Bad "Git（推荐）" "请安装 Git：https://git-scm.com/download/win" }
Write-Host ""
Write-Host ("自检完成：通过 " + $pass + " 项，缺失 " + $fail + " 项") -ForegroundColor Cyan
if ($fail -eq 0) { Write-Host "环境已就绪，可以运行 Deploy-FinalTask.cmd 或 FinalTask-Setup.cmd。" -ForegroundColor Green }
```

### Linux · check-env.sh

```bash
#!/usr/bin/env bash
# TodayLink 前置环境自检（Linux，只读检测，不安装任何软件）
# 用法：bash check-env.sh
pass=0; fail=0
ok()  { pass=$((pass+1)); echo "[通过] $1  $2"; }
bad() { fail=$((fail+1)); echo "[缺失] $1  $2"; }
echo "=== TodayLink 前置环境自检（Linux）==="
if command -v node >/dev/null 2>&1; then
  v=$(node -v); case "$v" in v20.*|v22.*) ok "Node.js 20/22 LTS" "$v";; *) bad "Node.js 20/22 LTS" "当前 $v，请安装 20 或 22 LTS";; esac
else bad "Node.js 20/22 LTS" "未安装，参考：curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash - && sudo apt-get install -y nodejs"; fi
if command -v npm >/dev/null 2>&1; then ok "npm" "$(npm -v)"; else bad "npm" "随 Node.js 一起安装"; fi
if command -v docker >/dev/null 2>&1; then ok "Docker（推荐）" "$(docker --version)"; else bad "Docker（推荐）" "未安装，将回退到 Node 直接运行模式"; fi
if docker compose version >/dev/null 2>&1; then ok "Docker Compose v2" "$(docker compose version --short 2>/dev/null)"; else bad "Docker Compose v2" "未检测到 compose 插件"; fi
for t in curl tar openssl git; do if command -v $t >/dev/null 2>&1; then ok "工具 $t" "$(command -v $t)"; else bad "工具 $t" "sudo apt-get install -y $t"; fi; done
if command -v timedatectl >/dev/null 2>&1; then ok "系统时区" "$(timedatectl show -p Timezone --value 2>/dev/null || echo unknown)（部署要求 Asia/Shanghai，install.sh 会自动设置）"; fi
if command -v ufw >/dev/null 2>&1; then echo "[信息] 已安装 ufw；请自行执行 sudo ufw status 确认 22/80/443 已放行"; fi
echo ""
echo "自检完成：通过 $pass 项，缺失 $fail 项"
if [ "$fail" -eq 0 ]; then echo "环境已就绪，可以运行 install.sh 部署服务端。"; fi
```

---

写于 2026 年 12 月 18 日 · 依据 v1.5.7 源码整理 · 更新于 GitHub 文字版
