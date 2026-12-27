# safety-proxy

为需要 `safety_identifier` 的模型服务补字段的本地转发代理。单文件 Java，零依赖。

## 它解决什么问题

部分商业版 API 密钥要求每个请求体带上一个**稳定、非 PII** 的 `safety_identifier`，缺失时直接返回：

```
{"error":{"message":"Commercial API keys require a stable, non-PII `safety_identifier`
(e.g., SHA-256 hash of your end-user ID, <=128 chars). Do not rotate it per session.",
"type":"invalid_request_error"},"code":400}
```

而 TRAE 等客户端的"自定义模型"面板只开放 API 格式、请求地址、模型 ID、API 密钥等固定项，无法注入自定义请求体字段。本代理在本机起一层转发，在转发前把该字段补齐。

## 环境要求

- JDK 11 及以上（用到 `HexFormat`）
- 无需构建工具、无需第三方依赖、无需先编译

## 快速开始

配置写在同目录的 `safety-proxy.conf` 里，启动时自动读取。也可以用 `start.cmd` 一键启动。

```powershell
# 方式一：自动读取同目录 safety-proxy.conf
java Proxy.java

# 方式二：用脚本启动（自带端口占用检查，日志写到 %TEMP%\safety-proxy\proxy.log）
start.cmd

# 方式三：命令行直接覆盖配置项
java Proxy.java --port=8788
```

启动输出：

```
[safety-proxy] listening  http://127.0.0.1:8787
[safety-proxy] upstream   https://api.example.com/
[safety-proxy] safety_id  4f2c8a1e9b7d3c5a8e6f0b2d4a7c9e1f3b5d7a9c2e4f6b8d0a2c4e6f8b0d2a4c
[safety-proxy] config     D:\tools\safety-proxy\safety-proxy.conf
```

## 配置文件

默认文件名 `safety-proxy.conf`，查找顺序：当前工作目录 → 程序所在目录。也可用 `--config=<路径>` 显式指定，此时文件必须存在，否则启动即报错退出。

格式为 `key=value`，`#` 或 `;` 开头为注释，空行忽略。值两侧的引号会被去掉。

```ini
upstream=https://api.example.com/
end-user-id=local-user
host=127.0.0.1
port=8787
connect-timeout-ms=30000
; log-file=C:/Users/你的用户名/AppData/Local/Temp/safety-proxy/proxy.log
```

可用的键：`upstream`、`end-user-id`、`safety-id`、`host`、`port`、`connect-timeout-ms`、`log-file`。

注意：**密钥不写在这里**。代理不保存密钥，`Authorization` 头由客户端携带并原样转发。

### 本地私有配置（safety-proxy.local.conf）

仓库里的 `safety-proxy.conf` 只是模板，里面的 `upstream`、`end-user-id` 都是占位示例值。真实参数请写到同目录的 `safety-proxy.local.conf`（已被 `.gitignore` 排除，不会入库）：

```ini
upstream=https://你的真实上游/
end-user-id=你的稳定标识
log-file=C:/Users/你的用户名/AppData/Local/Temp/safety-proxy/proxy.log
```

代理启动时先读 `safety-proxy.conf`，再读 `safety-proxy.local.conf`，后者中的键会覆盖前者同名键，无需改动模板文件。查找顺序：主配置同目录 → 当前工作目录 → 程序目录。启动日志与 `/health` 会显示实际加载的覆盖文件（`config_loc` / `config_local`）。

## 参数

优先级：**命令行 `--key=value` > 本地覆盖配置 > 配置文件 > 环境变量 > 默认值**。

| 参数 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `--config` | `CONFIG_FILE` | 自动查找 | 配置文件路径，仅命令行/环境变量可用 |
| `--upstream` | `UPSTREAM_URL` | `https://api.anthropic.com/v1/messages` | 上游地址。**以 `/` 结尾**时按请求路径拼接；否则所有请求固定转发到该地址 |
| `--end-user-id` | `END_USER_ID` | `trae-local` | 终端用户标识，非 PII，代理对其做 SHA-256 |
| `--safety-id` | `SAFETY_ID` | 无 | 直接指定 `safety_identifier`，优先于 `--end-user-id`；超过 128 字符时截断 |
| `--host` | `HOST` | `127.0.0.1` | 监听地址 |
| `--port` | `PORT` | `8787` | 监听端口 |
| `--connect-timeout-ms` | `CONNECT_TIMEOUT_MS` | `30000` | 连接上游超时 |
| `--log-file` | `LOG_FILE` | 无 | 指定后写入文件（追加模式），否则输出到控制台 |

`--upstream` 是否以 `/` 结尾决定路由模式，这是最容易配错的一项，详见下一节。

## 两种上游模式

### 路径透传模式（推荐）

`--upstream` 以 `/` 结尾。客户端请求什么路径，代理就转发到同名路径，并保留查询串。

```
upstream=https://api.example.com/
客户端 POST /v1/chat/completions  →  上游 POST https://api.example.com/v1/chat/completions
客户端 GET  /v1/models            →  上游 GET  https://api.example.com/v1/models
```

该模式下还会自动补齐漏写的 `/v1` 前缀，所以 `/chat/completions` 和 `/v1/chat/completions` 都能用。会被补齐的路径：`/chat/completions`、`/completions`、`/models`、`/embeddings`。

### 固定地址模式

`--upstream` 不以 `/` 结尾。所有请求一律转发到该完整地址，忽略客户端路径。

```
upstream=https://api.anthropic.com/v1/messages
客户端 POST /任意路径  →  上游 POST https://api.anthropic.com/v1/messages
```

适合只调用单一接口的场景。注意此模式下 `GET /v1/models` 之类请求也会被转到该地址，通常得到 404。

## 客户端配置（以 TRAE 为例）

设置 > 模型 > 添加模型 > 自定义模型，完整 URL 开关打开。

| 参数 | 上游是 OpenAI 兼容网关 | 上游是原生 Claude |
| --- | --- | --- |
| API 格式 | OpenAI Chat Completions 格式 | Anthropic Messages |
| 请求地址 | `http://127.0.0.1:8787/v1/chat/completions` | `http://127.0.0.1:8787/v1/messages` |
| 模型 ID | 与上游一致 | 与上游一致 |
| API 密钥 | 真实密钥，代理原样透传 | 同左 |

添加模型时客户端通常会真发一次请求校验，**先启动代理再添加**。

## 行为细节

**字段注入**
仅在 `Content-Type` 含 `json`、且请求体是以 `{` 开头的 JSON 对象时生效。在顶层插入 `"safety_identifier":"<值>"`。请求体已含该字段时原样放过，不覆盖调用方的取值。

**请求头处理**
`host`、`content-length`、`connection`、`keep-alive`、`te`、`trailer`、`transfer-encoding`、`upgrade`、`expect`、`proxy-*` 不透传，由本地连接重新生成。`accept-encoding` 主动剥离，迫使上游返回未压缩内容——否则 gzip 会让 SSE 无法逐块下发。

**响应处理**
状态码和响应头原样回传（同样过滤逐跳头）。响应体以分块方式流式回写，边读边 flush，因此 `stream: true` 的 SSE 能即时到达客户端，不会被缓冲成一次性输出。

**代理自身的接口**
`GET /health` 返回当前配置，可用于自检：

```json
{"ok":true,"safety_identifier":"8bd1fd...","upstream":"https://api.example.com/","config":".../safety-proxy.conf","config_local":".../safety-proxy.local.conf"}
```

`config` 为主配置文件路径，`config_local` 为本地覆盖文件路径（未加载时为空串）。

**错误处理**
上游连不上或超时，返回 `502` 与结构化错误：

```json
{"error":{"type":"proxy_error","message":"Connection refused"}}
```

上游正常返回的 4xx / 5xx 会原样透传，不做改写。

**并发**
`Executors.newCachedThreadPool()`，无连接数上限，每个请求独立处理。

## 日志

每行前缀为 ISO-8601 时间戳与 `[safety-proxy]`。请求完成时记录方法、路径、上游状态码，被注入时追加 `[injected]`：

```
2026-12-27T01:57:52.132634400Z [safety-proxy] POST /chat/completions -> 200 [injected]
```

日志**不记录**请求体、响应体和 `Authorization` 头，密钥不会落盘。

## 运维

```powershell
# 查看最近日志
Get-Content "$env:TEMP\safety-proxy\proxy.log" -Tail 20

# 停止（按命令行匹配本代理）
Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
  Where-Object { $_.CommandLine -like '*Proxy.java*' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }

# 确认端口占用
Get-NetTCPConnection -LocalPort 8787 -State Listen
```

代理是手工拉起的普通进程，**重启电脑后需要重新启动**。`start.cmd` 会自动读取同目录配置，适合放进计划任务。触发器设为"登录时"，操作填：

```
程序：  start.cmd 的完整路径
```

若不想用脚本，直接把 `java` 作为程序，参数只写配置文件路径即可——其余配置项都从 `safety-proxy.conf` 读：

```
程序：  java
参数：  <Proxy.java 完整路径> --log-file=%TEMP%\safety-proxy\proxy.log
```

同一端口只能有一个实例。需要并行跑多份时，用 `--port` 或改配置里的 `port` 区分。

## 安全说明

- 默认只监听 `127.0.0.1`，不对外暴露。若改成 `0.0.0.0`，必须自行加访问控制，否则本机密钥等于对局域网开放。
- 代理不读取、不保存、不打印密钥，`Authorization` 头原样转发给上游。
- `--safety-id` / `--end-user-id` 建议使用与真实用户身份无关的稳定字符串；一旦确定不要再改，改动等同于换了终端用户标识。

## 常见问题

**仍然报 `safety_identifier` 缺失**
确认请求确实经过代理。看日志有无对应记录：没有记录说明客户端没走代理，检查请求地址与端口。

**返回 404**
多为上游模式选错。上游是 API 网关时 `upstream` 必须以 `/` 结尾，否则所有请求都被塞到同一个固定路径。

**启动即报 `config file not found`**
用了 `--config=<路径>` 显式指定，但文件不存在。改对路径，或去掉 `--config` 让代理自动查找同目录的 `safety-proxy.conf`。

**改了配置文件不生效**
配置文件只在启动时读取一次，改完需要重启代理。另外命令行参数优先级高于配置，检查启动命令里有没有旧的 `--upstream` / `--port` 覆盖了配置。

**返回 400 且提示 content 类型错误**
客户端 API 格式与上游不匹配。OpenAI 兼容网关选 Chat Completions（图片用 `image_url`），原生 Claude 选 Anthropic Messages（图片用 `image` + `source`）。

**SSE 卡住、一次性返回全文**
检查代理日志是否正常 200。若上游强制压缩，确认 `accept-encoding` 未被其他中间层加回。

**`java: command not found`**
需要 JDK 11+，仅安装 JRE 不够（源码模式依赖编译器）。

## 许可证

[MIT](LICENSE)
