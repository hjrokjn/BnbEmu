# CA.exe Direct3D 9 代理 DLL (`client-proxy`)

面向美服老版本 `CA.exe`（32 位 x86，默认通过 `LoadLibraryA("D3D9.DLL")` 加载系统 D3D9）的轻量代理库，当前内置**窗口化锐利整数缩放（`D3DTEXF_POINT`）与鼠标坐标等比映射**，并预留了 `IFeature` 扩展接口方便后续继续挂接功能。

## 构建

需要 Visual Studio 2022 的 C++ x86 工具链（已静态链接 `/MT`，产物无额外 VC++ 运行库依赖）：

```bat
client-proxy\build.cmd
```

也可使用 CMake 的 Win32 工具链配置编译。产物输出在 `client-proxy\dist\`：
- `d3d9.dll`
- `ca_proxy.ini`

## 使用方式

将 `d3d9.dll` 和 `ca_proxy.ini` 一并复制到 `CA.exe` 同目录（例如 `F:\Games\PopTag\`）即可，配置文件始终按 `d3d9.dll` 所在目录读取：

```ini
[General]
Enabled=1        ; 总开关：0 = 纯透传系统 d3d9.dll，不包裹设备
SkipIntro=1      ; 跳过开场视频 nm.bik（0 = 正常播放，1 = 跳过）
AutoLoginAccount=; 配置账号后启动时自动填入该账号与默认密码 123456 并登录一次（留空关闭）

[Display]
IntegerScale=1   ; 窗口模式整数缩放开关
Scale=2          ; 缩放倍数（1..8，默认 2 即 800x600 -> 1600x1200）
DpiAware=1       ; 启用 Per-Monitor V2 DPI 感知（回退 SetProcessDPIAware）
CenterWindow=1   ; 放大后在当前显示器工作区内居中

[Debug]
Log=0            ; 设为 1 时在同目录输出 ca_proxy.log
```

## 后续扩展功能

1. 在 `src/features/` 下新增类继承 `IFeature`（见 `src/feature.h`），按需覆写 `OnAttach`、`OnCreateDeviceBefore/After`、`OnResetBefore/After`、`OnPresentBefore/After`、`OnWndProc/After` 等回调（设备回调收到的均是底层真实 `IDirect3DDevice9*`，无需担心递归）。
2. 如需新配置项，直接调用 `config::ReadBool` / `config::ReadInt` / `config::ReadString` 读取 `ca_proxy.ini`。
3. 在 `src/dllmain.cpp` 的 `RegisterFeatures()` 中注册实例，并将 `.cpp` 加入 `build.cmd` 与 `CMakeLists.txt`。
