# Windows 版构建

本分支存放两个 Windows 桌面版（WPF + WebView2）的打包产物，可直接下载解压使用。

| 应用 | 文件 | 说明 |
| --- | --- | --- |
| クレイヴ・サーガX | `CraveSagaX-PC-1.0.zip` | 神絆の導師 PC 竖屏壳，自动裁切只保留游戏画面 |
| クリステの遺宝X | `KurisuteNoIhouX-PC-1.0.zip` | クリステの遺宝X PC 壳 |

## 运行要求

- Windows 10/11（自带 WebView2 Runtime，未安装时请先安装 [Evergreen WebView2 Runtime](https://developer.microsoft.com/microsoft-edge/webview2/)）
- 需要 .NET 10 Desktop Runtime（x64）
- 游戏加载需要可访问 DMM；默认走 HTTP 代理 `127.0.0.1:7897`，可在 F1 设置中修改或关闭

解压后运行对应目录下的 exe 即可。登录、验证码等均需在本应用内自行完成。
