# 分片上传已签名 APK

工作流需要先存在于 GitHub 默认分支 `develop`，并允许 GitHub Actions 访问 Release。上传脚本使用 Python 3 和 Git，默认读取本机 Git Credential Manager 的 GitHub 凭据，也可以通过环境变量 `GH_TOKEN` 提供具有仓库 Contents 写权限和 Actions 写权限的凭据。不要把令牌或签名密钥写进仓库或命令行。

1. 在 GitHub 创建或打开 Release 草稿，确定其数字 ID。当前草稿 ID 可从 GitHub API 的 Release 响应中获取。
2. 在仓库根目录执行：

   ```powershell
   python scripts/release_parts.py upload --release-id 496745459 --apk ComicLab/app/release/ComicLab.apk
   ```

   将 ID 和 APK 路径替换为本次发布的值。脚本按 8 MiB 切分，最多并行上传两片。网络中断后重新运行同一命令，SHA-256 一致且已完成的附件会跳过。日志中“已交给网络”的字节数是客户端写入进度，只有“GitHub 已确认上传”才代表服务端已确认附件。
3. 上传完成后脚本会请求运行 GitHub Actions。查看 Actions 中的 **Merge APK release parts** 日志，确认合并、校验、上传及清理均成功。自动触发失败时脚本会输出手动运行所需的 Release ID 和 SHA-256。
4. 在 Release 草稿中确认完整 `ComicLab.apk` 后，再按自己的发布流程发布。工作流不会发布草稿。

脚本只处理 Release 草稿，不覆盖现有同名文件。对于同名但状态、大小或哈希不匹配的附件，脚本会停止并保留附件供检查。工作流在完整 APK 上传并校验通过后，只清理该任务清单中指定的临时附件。失败时保留已上传分片，方便重试。签名密钥不参与此过程。
