# OK
感谢[OKGO](https://github.com/jeasonlzy/okhttp-OkGo)
OKhttp网络请求框架、优化修改至OKGO

## 文档

- [上游 OKGo 文档与 Wiki 存档](docs/okgo-upstream/INDEX.md)：包含上游 README、Wiki 页面和已获取的图片。
- [原中文说明](README_CN.md)
- [OkDownload 摘要校验与文件复用](docs/okdownload-checksum.md)

#### 2026.12.09 - 1.4.1
1. 增加请求级备用域名方法，优化故障转移与重试
2. 完善原有逻辑
3. 增加极速下载功能-校验本地文件md5等摘要算法，实现已有文件复用
4. 完善okserver逻辑

#### 2026.12.01 - 1.4.0
1. 增加多域名配置，内部实现故障转移与重试
2. 增加api()接口，用于配置不同请求

#### 2026.09.15 - 1.3.5
1. 优化部分回调参数、变量命名

#### 2025.10.28
1. 优化部分注解

#### 2025.10.28
1. 优化重连次数

#### 2025.10.28
1. 优化getUserAgent

#### 2025.10.27
1. 将JsonCallback移植过来

#### 2024.09.19
1. 更换部分日志等级
2. 修改回调方法

#### 2024.06.17
1. 整理优化至[OKGO](https://github.com/jeasonlzy/okhttp-OkGo),更换最新依赖与SDK版本
2. 更换日志打印至ILog框架，更加灵活控制日志输出
3. 增加一个通用封装的OkHttp类
