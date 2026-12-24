# 砚屿 Android · ChatGPT 订阅登录实验

目标：在 Android APK 中通过 OpenAI 官方 Sign in with ChatGPT 的开源工具订阅额度授权进行文字聊天，不要求 API Key。网页端不启用 OAuth 登录。

## 实现
- chatgpt-subscription.js：设置面板提供独立 ChatGPT 订阅登录，模型列表来自登录账号，可为每段对话选择模型。
- NativeSiwcBridge.kt：系统浏览器授权，127.0.0.1 本地 OAuth 回调，PKCE S256 / state / OIDC nonce / 动态注册 / 复用 client_id 和 host ID。
- 使用 OpenAI JWKS 验证 RS256 ID token 签名及 issuer、audience、nonce、过期时间；检查订阅权限。
- Android Keystore AES-GCM 加密凭据，凭据不会返回 JavaScript 或存入 GitHub。
- Responses API 强制 store=false 和 stream=true，验证 response.completed，处理 token 刷新和退出撤销。

## 使用
1. 安装通过 CI 构建的新 APK，打开「设置 → ChatGPT 订阅」。
2. 点击 Continue with ChatGPT，在系统浏览器完成账号授权。
3. 回砚屿选择账号返回的模型，点击「当前对话使用此模型」。
4. 可随时改用原来的 API 渠道，不改动现有角色、书房、MCP 数据。

## 限制与待测试
- Android 单账号 MVP，网页端不支持。此渠道目前仅文字聊天，不支持 MCP 工具、图片、视频、语音、文件或生图，其他 API 功能保持不变。
- 不会自动同步 ChatGPT 网页聊天、Memory 或当前 ChatGPT 对话；仅发送砚屿自己的本地聊天、角色提示词与记忆。
- 不自动把 ChatGPT 订阅请求混进自定义 API 的备用渠道。
- 未完成真机首次注册、重复登录、退出、令牌过期刷新和模型调用测试前，不应宣称可以正式使用。
- 因砚屿网页外壳来自 GitHub Pages，原生 JS 桥仅可授予可信页面；发布前应审查同源脚本与 CSP。

官方文档：
https://developers.openai.com/siwc/token-sharing-open-source
https://developers.openai.com/siwc/token-sharing-open-source/sign-in
https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference
https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations