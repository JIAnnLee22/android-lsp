# Android LSP 仓库协作规则

开发按 [android-lsp-architecture.md](android-lsp-architecture.md) 的阶段和验收要求推进。

## 阶段交付：必须提交并推送

- 远端 `origin`：`git@github.com:JIAnnLee22/android-lsp.git`，默认交付分支 `main`。
- 每完成一个可独立验收的功能阶段，立即运行相关检查，记录结果与限制，审查 `git status --short` 和 `git diff --cached`，只暂存该阶段的文件。不得提交凭据、本地 SDK、用户工程依赖或构建产物。
- 验证通过后，**每个阶段单独 `git commit`，随即 `git push origin main`**。提交信息写明阶段编号和功能；不要等多个阶段全部完成才一起提交或推送。若用户指定其他交付分支，改用对应分支。
- 推送后核对远端分支与本地提交哈希一致，再报告阶段完成。推送失败时保留本地提交，说明阻塞和未推送的哈希；禁止强制推送或覆盖他人改动。
- 并行子代理只在隔离工作树交付改动，由主代理审核、集成、验证并执行上述提交与推送，避免多个代理同时写入交付分支。
