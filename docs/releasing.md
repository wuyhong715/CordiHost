# 发布 CordiHost

首个公开版本使用 GitHub Release。日常 `main` 构建仍然只提供调试签名 APK，发布工作流只接受形如 `v0.7.0` 的版本 tag，并上传一个可覆盖升级的发布签名 APK 和 SHA-256 文件。

## 一次性准备发布签名

在本地安全目录生成一个长期保管的密钥。不要把 keystore、密码或 base64 文件提交到仓库。

```sh
mkdir -p ~/.config/cordihost
keytool -genkeypair -v \
  -keystore ~/.config/cordihost/release.jks \
  -alias cordihost \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 ~/.config/cordihost/release.jks > /tmp/cordihost-release.jks.b64
```

在 GitHub 仓库的 `Settings → Secrets and variables → Actions` 添加四个 **Repository secrets**。

| Secret | 值 |
| --- | --- |
| `CORDIHOST_RELEASE_KEYSTORE_BASE64` | `/tmp/cordihost-release.jks.b64` 的完整内容 |
| `CORDIHOST_RELEASE_STORE_PASSWORD` | 生成 keystore 时设置的密码 |
| `CORDIHOST_RELEASE_KEY_ALIAS` | 上例为 `cordihost` |
| `CORDIHOST_RELEASE_KEY_PASSWORD` | 生成 key pair 时设置的密码 |

`release.jks` 必须离线备份。丢失它以后，Android 无法把新版本安装到旧版本之上，只能改用新的 application id 或让用户卸载重装。

## 发布第一个版本

先把代码合并到 `main`，确认 `CordiHost` 工作流的 guest、Android 和设备验收任务均为绿色。当前版本默认是 `0.7.0`，因此首个 tag 使用：

```sh
git checkout main
git pull --ff-only origin main
git tag -a v0.7.0 -m "CordiHost 0.7.0"
git push origin v0.7.0
```

推送 tag 后，`CordiHost release` 会依次完成以下步骤：

1. 重跑 guest 单元测试，构建并启动验证 Debian ARM64 系统盘。
2. 准备 Android 原生终端和 WebView 资源。
3. 用四个 Secrets 中的密钥构建 release APK，运行单元测试、lint、APK 内容校验和 `apksigner verify`。
4. 在仓库的 **Releases** 页面创建 `CordiHost v0.7.0`，附上 APK 和 `.sha256`。

安装前在下载目录执行：

```sh
sha256sum -c CordiHost-0.7.0.apk.sha256
```

## 后续版本

每次发布都要先递增 `versionName` 所对应的 tag，例如 `v0.7.1` 或 `v0.8.0`，再推送 tag。工作流会把 `major.minor.patch` 映射为单调递增的 Android `versionCode`。不要删除或替换发布签名 Secrets。

如果只是想重新打包已有 tag，可在 Actions 手动运行 `CordiHost release`，填写该 tag。它要求对应 tag 已存在，并会拒绝非 semver tag。
