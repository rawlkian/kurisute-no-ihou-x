# Windows 版构建

本分支存放两个 Windows 桌面版（WPF + WebView2）的打包产物与源码，可直接下载解压使用。

| 应用 | 文件 | 说明 |
| --- | --- | --- |
| クレイヴ・サーガX | `CraveSagaX-PC-1.0.4.zip` | 神絆の導師 PC 竖屏壳，自动裁切只保留游戏画面；游戏内横屏场景自动切换，结束后恢复竖屏；修复横屏 ADV 场景画面全黑、启动阶段误切横屏、横屏 ADV 按钮点击无响应 |
| クリステの遺宝X | `KurisuteNoIhouX-PC-1.0.1.zip` | クリステの遺宝X PC 壳 |

## 源码

源码位于 `src/KurisuteNoIhouX` 和 `src/CraveSagaX`，使用 .NET 10 SDK 构建：

```powershell
dotnet publish src/KurisuteNoIhouX/KurisuteNoIhouX.csproj -c Release -r win-x64 --self-contained false
dotnet publish src/CraveSagaX/CraveSagaX.csproj -c Release -r win-x64 --self-contained false
```

## 运行要求

- Windows 10/11（自带 WebView2 Runtime，未安装时请先安装 [Evergreen WebView2 Runtime](https://developer.microsoft.com/microsoft-edge/webview2/)）
- 需要 .NET 10 Desktop Runtime（x64）
- 游戏加载需要可访问 DMM；默认走 HTTP 代理 `127.0.0.1:7897`，可在 F1 设置中修改或关闭

解压后运行对应目录下的 exe 即可。登录、验证码等均需在本应用内自行完成。
