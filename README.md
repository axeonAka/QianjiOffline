# QianjiOffline (钱迹纯离线)

轻量级 LSPosed 模块源码仓库，面向钱迹 `4.7.0b2`（`versionCode: 1285`）。无需 Gradle，仅依赖本地 JDK 21 + Android SDK + Build Tools，通过 `build.ps1` 一键编译、打包并签名。

## 快速构建

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 `
  -PackageId "io.github.<your-github-username>.qianjioffline" `
  -VersionCode 100 `
  -VersionName "1.0.0" `
  -KeystorePath "path\to\release.jks"
```

## 目录结构

- `src/io/github/qianjioffline/module/MainHook.java`：入口、版本护栏（`SUPPORTED_VERSION_CODE = 1285`）、同步阻断、`fee == 0` 转账/还款余额修补、离线 Toast 脱敏拦截
- `src/io/github/qianjioffline/module/OfflineApiHooks.java`：资产/分类/标签/预算/账本服务端先行接口本地化、自定义分类图标持久化存储（`files/offline_cate_icons/`）及旧缓存自动迁移
- `stubs/`：仅用于编译期的 Xposed API 与 `AndroidAppHelper` 桩代码（不打入 `classes.dex`）
- `AndroidManifest.xml` / `assets/xposed_init` / `res/`：LSPosed 模块清单与推荐作用域

详见 [LICENSE](LICENSE)。
