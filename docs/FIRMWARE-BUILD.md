# 编译esp32固件

1. 下载`xiaozhi-esp32`
   项目，按照官方文档配置开发环境[《搭建环境与本地构建》](https://docs.xiaozhi.me/zh/development/build-firmware.html)（注：上游 `xiaozhi-esp32` 最新主干现要求 `ESP-IDF v6.0.1+`，推荐 `release/v6.1` 分支，不再支持 `5.x`；最新主干构建脚本亦已改为 `python scripts/build.py <板型>`，建议直接按该官方文档完成构建，下方 `release.py` 步骤仅适用于早期版本固件）

# 1.6.2以下版本固件

> 端口不要写错：**WebSocket 由 dialogue 进程监听 8092**，OTA 由 server 进程监听 8091，两个是不同的进程、不同的端口。
> 本节写进固件的是 WebSocket 地址，用 8092；下一节 1.6.2 以后固件写的是 OTA 地址，用 8091。

2. 打开`xiaozhi-esp32/main/Kconfig.projbuild`文件，找到`WEBSOCKET_URL`的`default`的内容，把`wss://api.tenclass.net`
   改成你自己的地址，例如，我的接口地址是`ws://192.168.1.25:8092`，就把内容改成这个。

修改前：

```
config WEBSOCKET_URL
    depends on CONNECTION_TYPE_WEBSOCKET
    string "Websocket URL"
    default "wss://api.tenclass.net/xiaozhi/v1/"
    help
        Communication with the server through websocket after wake up.
```

修改后(示例)：

```
config WEBSOCKET_URL
    depends on CONNECTION_TYPE_WEBSOCKET
    string "Websocket URL"
    default "ws://192.168.5.167:8092/ws/xiaozhi/v1/"
    help
        Communication with the server through websocket after wake up.
```

注意：你的地址是`ws://`开头，不是`wss://`开头，一定不要写错了。

# 1.6.2以后固件

找到`OTA_URL`的`default`的内容，把`https://api.tenclass.net/xiaozhi/ota/`
   改成你自己的地址，例如，我的接口地址是`http://192.168.5.165:8091/api/device/ota/`，就把内容改成这个。

修改前：
```
config OTA_VERSION_URL
    string "OTA Version URL"
    default "https://api.tenclass.net/xiaozhi/ota/"
    help
        The application will access this URL to check for updates.
```

修改后(示例)：
```
config OTA_VERSION_URL
    string "OTA Version URL"
    default "http://192.168.5.167:8091/api/device/ota"
    help
        The application will access this URL to check for updates.
```

注意：你的地址是`http://`开头，不是`https://`开头，一定不要写错了。


3. 设置编译参数

```
# 终端命令行进入xiaozhi-esp32的根目录
cd xiaozhi-esp32
# 例如我使用的板子是esp32s3，所以设置编译目标为esp32s3，如果你的板子是其他型号，请替换成对应的型号
idf.py set-target esp32s3
# 进入菜单配置
idf.py menuconfig
```

进入菜单配置后，再进入`Xiaozhi Assistant`，将`BOARD_TYPE`设置你板子的具体型号
保存退出，回到终端命令行。

4. 编译固件

```
idf.py build
```

如果是vscode安装的idf可以使用`F1`或者`ctrl+shift+p`,输入idf然后直接选择进行编译

还可以直接进行烧录不用接下来的操作

<img src="./images/vscode_idf.png" width="500px"/>

5. 打包bin固件

```
cd scripts
python release.py
```

编译成功后，会在项目根目录下的`build`目录下生成固件文件`merged-binary.bin`。
这个`merged-binary.bin`就是要烧录到硬件上的固件文件。

注意：如果执行到第二命令后，报了“zip”相关的错误，请忽略这个错误，只要`build`目录下生成固件文件`merged-binary.bin`
，对你没有太大影响，请继续。

6. 烧录固件
   将esp32设备连接电脑，使用chrome浏览器，打开以下网址

```
https://espressif.github.io/esp-launchpad/
```

无 IDF 开发环境的浏览器 Web 端或 Flash 工具烧录步骤，请参考官方文档[《烧录与升级固件》](https://docs.xiaozhi.me/zh/firmware/flashing.html)（如使用上方 ESP-Launchpad，连接设备串口后在 DIY 页面选择编译生成的 `merged-binary.bin` 按完整合并镜像起始地址（`0x0`）烧录即可）。

烧录成功且联网成功后，通过唤醒词唤醒小智，留意server端输出的控制台信息。
