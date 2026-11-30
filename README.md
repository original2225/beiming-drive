# 北冥云盘 · beiming-drive

自建网盘：Java 后端 + Vue 前端，单机 Docker 部署，文件存在自己的服务器上。

![我的文件](docs/screenshots/02-home.png)

## 功能

### 文件

- 上传单个文件，或选整个文件夹（按原目录结构逐级建好再落文件）
- 大文件分片上传
- 目录不限层级：新建、重命名、移动（拒绝成环与重名）
- 在线预览：图片、视频、音频、PDF、文本、Markdown；html / svg 不内联
- 文件夹打包下载（流式 zip，不落临时文件）
- 缩略图：上传时预生成 320px
- 历史版本：同名覆盖时保留旧内容，可回退，最多 20 版
- 回收站：还原、彻底删除，30 天后自动清理
- 收藏、全局搜索（中文路径可用）

### 分享

- 分享链接，可选提取码、有效期（小时）、下载次数上限
- 分享页 `/s/{id}`、文件直链、二维码
- 「保存到我的网盘」转存，相同内容零拷贝
- 设为公开后游客可直接浏览下载，不需要账号

### 下载

- HTTP Range，浏览器内断点续传
- **多线程交给本机下载器**（Gopeed 等外部程序）：文件右键 / 预览窗 / 分享直链都能一键推过去，
  云盘只发地址、不转发流量，服务器带宽不被下载占满
- 按用户设置下载限速

### 账号与权限

- 注册（可配邮箱 / QQ 白名单）、登录、找回密码
- 头像、昵称、个人简介、修改密码
- 三级角色：用户 / 管理员 / 超级管理员
- 目录级 ACL 权限
- 登录失败保护与审计日志

### 管理

- 用户列表、封禁、配额调整
- 存储回收：回收站清理与孤儿文件对账
- 备份脚本：`backup` / `verify`（恢复演练）/ `restore`

## 快速开始

需要 Docker 与 Docker Compose。

```bash
cp .env.example .env
vi .env          # 至少改 POSTGRES_PASSWORD 和 DRIVE_JWT_SECRET
docker compose -f compose.prod.yml up -d --build
```

JWT 密钥至少 32 字节，可以直接生成一个：

```bash
sed -i "s|^DRIVE_JWT_SECRET=.*|DRIVE_JWT_SECRET=$(openssl rand -hex 32)|" .env
```

启动后访问 `http://<服务器IP>:8140`。**第一个注册的账号自动成为超级管理员**，部署完先把它注册掉。

数据保存在 Docker 命名卷中，重建容器不会丢失：

| 卷 | 内容 |
|---|---|
| `pgdata` | PostgreSQL 数据库（用户、目录树、分享） |
| `blobs` | 文件实体（按 sha256 分层，相同内容自动去重） |
| `remote` | 早期内置下载器的临时分片（功能已撤，只剩历史数据，不需要备份） |
| `searchidx` | 搜索索引（派生数据，可重建） |

备份只需要 `pgdata` 和 `blobs` 两个卷。

## 使用指南

面向使用者：登录、上传、分享、下载、回收站、常见问题 —— [docs/云盘使用指南.md](docs/云盘使用指南.md)

## 截图

| 在线预览 | 右键菜单（文件） |
|---|---|
| ![预览](docs/screenshots/05-preview.png) | ![右键](docs/screenshots/08-context-menu.png) |

| 右键菜单（空白处） | 新建菜单 |
|---|---|
| ![右键](docs/screenshots/13-context-blank.png) | ![新建](docs/screenshots/17-new-menu.png) |

## 技术栈

- 后端：Java 21、Spring Boot 3.3.5、Spring JDBC、Flyway、jjwt
- 数据库：PostgreSQL 16（不暴露端口，只有应用容器可连）
- 前端：Vue 3 + Vite，构建产物由后端静态托管

对外只有一个端口 `8140`，页面和 API 同源。

## 目录结构

```
beiming-drive/
├── backend/         Spring Boot 后端
│   └── src/main/java/games/beiming/drive/
│       ├── auth/      认证、角色、审计
│       ├── fs/        目录树、上传、预览、回收站、ACL
│       ├── share/     分享链接与转存
│       ├── storage/   文件实体存储
│       ├── search/    全文搜索
│       ├── admin/     管理接口
│       └── web/       前端静态托管
├── frontend/        Vue 3 前端
├── scripts/         备份、同步、验证脚本
└── docs/            使用指南与截图
```

## 本地开发

```bash
docker compose up -d                 # 只起数据库（映射 5440）
cd backend && mvn spring-boot:run    # 后端，8140
cd frontend && npm run dev           # 前端，5174，代理 /api 到 8140
```

## 已知限制

- 网页端上传暂未接入续传：服务端保留已传分片，但断线后需要重新选一次文件
- 目录级 ACL 通过管理接口配置，页面上只有「设为公开」一个入口
- 没有 WebDAV、对象存储、在线编辑
