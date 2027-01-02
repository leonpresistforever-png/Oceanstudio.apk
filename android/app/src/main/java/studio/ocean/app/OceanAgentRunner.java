package studio.ocean.app;

import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import org.json.JSONObject;
import studio.ocean.app.terminal.OceanTerminalActivity;
import studio.ocean.app.terminal.OceanTerminalRuntimeService;
import studio.ocean.app.runtime.RuntimePortsActivity;
import studio.ocean.app.providers.model.AuthStrategy;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.router.SmartRouter;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.providers.cli.AntigravityCliAdapter;
import studio.ocean.app.providers.cli.ClaudeCodeCliAdapter;
import studio.ocean.app.providers.cli.CodexCliAdapter;
import studio.ocean.app.providers.cli.KimiCliAdapter;
import studio.ocean.app.providers.cli.OfficialCliAdapter;
import studio.ocean.app.providers.ProviderExecutionEngine;
import studio.ocean.app.mcp.McpClientManager;

/** Connects explicit provider tool calls to the native runtime; prose is never executable. */
public final class OceanAgentRunner {
    public interface ConnectionCallback { void onSuccess(); void onFailure(String error); }
    public interface AgentCallback {
        void onThought(String thought);
        void onToolStart(String toolName, String command);
        void onToolOutput(String outputChunk);
        void onToolComplete(int exitCode);
        void onResponse(String response);
        void onError(String error);
    }

    private final Context context;
    private final OceanByokManager byokManager;
    private final OceanAgentSettings agentSettings;
    private final ProviderConnectionStore connectionStore;
    private final SmartRouter smartRouter = new SmartRouter();
    private final CredentialVault credentialVault;
    private final ProviderExecutionEngine providerExecutionEngine;
    private final McpClientManager mcpClientManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread worker;
    private volatile HttpURLConnection activeConnection;
    private OceanAgentConversation conversation;
    private String conversationDigest;

    public OceanAgentRunner(Context context) {
        this.context = context.getApplicationContext();
        byokManager = new OceanByokManager(this.context);
        agentSettings = new OceanAgentSettings(this.context);
        connectionStore = new ProviderConnectionStore(this.context);
        credentialVault = new CredentialVault(this.context);
        providerExecutionEngine = new ProviderExecutionEngine(this.context);
        mcpClientManager = McpClientManager.getInstance(this.context);
    }
    public boolean isRunning() { return running.get(); }
    public void cancel() {
        Thread active = worker;
        if (active != null) active.interrupt();
        HttpURLConnection connection = activeConnection;
        if (connection != null) new Thread(connection::disconnect, "ocean-cancel-http").start();
    }
    public void resetConversation() {
        if (running.get()) throw new IllegalStateException("Stop the current request before starting a new chat");
        conversation = null;
        conversationDigest = null;
    }

    public void processPrompt(String prompt, AgentCallback callback) {
        if (prompt == null || prompt.trim().isEmpty()) return;
        if (!running.compareAndSet(false, true)) {
            mainHandler.post(() -> callback.onError("Another request is running. Stop it before starting a new one."));
            return;
        }
        CrashSurvival.mark("START_AGENT_WORKER");
        worker = new Thread(() -> {
            try {
                CrashSurvival.mark("AGENT_WORKER_RUNNING");
                String text = prompt.trim(), result;
                if (OceanAgentRequests.opensTerminal(text)) {
                    openTerminal(callback);
                    result = "Ocean Terminal opened.";
                } else {
                    String command = OceanAgentRequests.explicitCommand(text);
                    if (command != null) {
                        if (!pluginConnected("terminal")) throw new IOException("Ocean Terminal plugin is disconnected in Plugins.");
                        JSONObject execution = runTerminal(command, null, agentSettings.commandTimeoutSeconds(), callback);
                        result = execution.optInt("exit_code", -1) == 0 ? "Command completed. Output is shown above."
                                : "Command exited with code " + execution.optInt("exit_code", -1) + ". " + execution.optString("error", "Review its output above.");
                    } else {
                        // Directive 2026-10-02 §11.3: Check if persistent "Local model override" is enabled
                        studio.ocean.app.models.local.LocalModelManager lmm = studio.ocean.app.models.local.LocalModelManager.getInstance(context);
                        List<ProviderConnection> activeConns = connectionStore.listConnections();
                        SmartRouter.RouteDecision decision = null;
                        if (lmm.isLocalOverrideEnabled()) {
                            status(callback, "Checking your local inference server…");
                            studio.ocean.app.models.local.LocalModel connectedLocal = lmm.ensureConnectedModel();
                            if (connectedLocal == null) throw new IOException("Reconnect your local model in Local Models. Local-only mode is enabled.");
                            if (connectedLocal != null) {
                                ProviderConnection localConn = connectionStore.findByProviderId(studio.ocean.app.providers.ProviderRegistry.ID_LOCAL);
                                if (localConn != null) {
                                    decision = new SmartRouter.RouteDecision(localConn, localConn.selectedModel, "Local model override enabled: " + connectedLocal.displayName);
                                }
                            }
                            if (decision == null) throw new IOException("The local model has no verified provider route. Reconnect it in Local Models.");
                        }
                        if (decision == null) {
                            android.content.SharedPreferences routePrefs = context.getSharedPreferences("ocean_agent_route", Context.MODE_PRIVATE);
                            String preferredProvider = routePrefs.getString("preferred_provider_id", "");
                            decision = smartRouter.selectRoute(activeConns, false, false, true,
                                    preferredProvider.isEmpty() ? null : preferredProvider, false);
                            String preferredModel = routePrefs.getString("preferred_model", "");
                            if (decision != null && !preferredProvider.isEmpty()
                                    && preferredProvider.equalsIgnoreCase(decision.connection.providerId)
                                    && !preferredModel.isEmpty()) {
                                decision = new SmartRouter.RouteDecision(decision.connection, preferredModel, decision.rationale);
                            }
                        }

                        if (decision != null && decision.connection.strategy == AuthStrategy.OFFICIAL_CLI) {
                            status(callback, decision.rationale);
                            File toolsDir = new File(context.getFilesDir(), "usr/bin");
                            OfficialCliAdapter adapter = providerExecutionEngine.resolveCliAdapter(decision.connection.providerId);
                            if (adapter == null) {
                                if ("antigravity".equals(decision.connection.providerId)
                                        || "antigravity_ide".equals(decision.connection.providerId)
                                        || "antigravity_20".equals(decision.connection.providerId)) {
                                    adapter = new AntigravityCliAdapter(toolsDir);
                                } else if ("kimi".equals(decision.connection.providerId)) adapter = new KimiCliAdapter(toolsDir);
                                else if ("openai".equals(decision.connection.providerId)) adapter = new CodexCliAdapter(toolsDir);
                                else if ("anthropic".equals(decision.connection.providerId)) adapter = new ClaudeCodeCliAdapter(toolsDir);
                            }

                            if (adapter != null && adapter.isInstalled()) {
                                StringBuilder cliOutput = new StringBuilder();
                                CountDownLatch latch = new CountDownLatch(1);
                                int[] exitCode = new int[]{-1};
                                adapter.runHeadless(text, new OfficialCliAdapter.StreamCallback() {
                                    @Override public void onLine(String rawLine) { mainHandler.post(() -> callback.onToolOutput(rawLine)); }
                                    @Override public void onJson(JSONObject json) {
                                        String piece = json.optString("response", json.optString("text", json.optString("content", "")));
                                        if (!piece.isEmpty()) cliOutput.append(piece);
                                    }
                                    @Override public void onError(String error) { mainHandler.post(() -> callback.onThought("[CLI stderr] " + error)); }
                                    @Override public void onComplete(int exit) { exitCode[0] = exit; latch.countDown(); }
                                });
                                boolean finished = latch.await(agentSettings.commandTimeoutSeconds(), TimeUnit.SECONDS);
                                if (!finished) throw new IOException("CLI execution timed out after " + agentSettings.commandTimeoutSeconds() + "s");
                                result = cliOutput.length() > 0 ? cliOutput.toString() : "CLI execution completed with code " + exitCode[0];
                            } else {
                                throw new IOException("CLI tool for " + decision.connection.providerId + " is not installed.");
                            }
                        } else {
                            OceanModelConfig config;
                            if (decision != null && (decision.connection.strategy == AuthStrategy.API_KEY
                                    || decision.connection.strategy == AuthStrategy.CUSTOM_ENDPOINT
                                    || decision.connection.strategy == AuthStrategy.DIRECT_OAUTH
                                    || decision.connection.strategy == AuthStrategy.DEVICE_CODE
                                    || decision.connection.strategy == AuthStrategy.OFFICIAL_OAUTH
                                    || decision.connection.strategy == AuthStrategy.GATEWAY
                                    || decision.connection.strategy == AuthStrategy.LOCAL)) {
                                if (decision.connection.scopes != null && decision.connection.scopes.contains("session:cookie")) {
                                    throw new IOException("Browser session cookies for " + decision.connection.providerId
                                            + " cannot run chat completions. Add an API key (Bearer) or use Direct Connect OAuth.");
                                }
                                if (decision.connection.strategy == AuthStrategy.GATEWAY)
                                    studio.ocean.app.providers.gateway.OceanGatewayManager.get(context).ensureReady();
                                String tokenOrKey = credentialVault.retrieve(decision.connection.credentialRef);
                                String mappedProvider = decision.connection.strategy == AuthStrategy.GATEWAY
                                        ? "gateway"
                                        : ProviderExecutionEngine.normalizeModelConfigProvider(decision.connection.providerId);
                                config = new OceanModelConfig(mappedProvider,
                                        decision.selectedModel, tokenOrKey != null ? tokenOrKey : "",
                                        decision.connection.strategy == AuthStrategy.GATEWAY ? studio.ocean.app.providers.gateway.OceanGatewayManager.get(context).baseUrl() : decision.connection.baseUrl);
                            } else {
                                if (!byokManager.isVerified()) throw new IOException("Connect a model in BYOK Models & APIs using Save & Test Connection.");
                                config = configuredModel();
                            }
                            studio.ocean.app.models.local.LocalModel localModel = config.provider.equals("local") ? lmm.getConnectedModel() : null;
                            studio.ocean.app.models.local.LocalGenerationSettings localSettings = localModel == null ? null : lmm.generationSettings(localModel);
                            org.json.JSONArray extraTools = OceanConnectedToolBridge.buildExtraToolDeclarations(context, mcpClientManager);
                            String digest = (decision != null ? decision.connection.id : byokManager.configurationDigest())
                                    + "|" + config.provider + "|" + config.model + "|" + config.baseUrl + "|" + agentSettings.signature(context)
                                    + "|ext:" + extraTools.length()
                                    + (localSettings == null ? "" : "|" + localSettings.signature());
                            if (conversation == null || !digest.equals(conversationDigest)) {
                                conversation = localSettings == null
                                        ? new OceanAgentConversation(config.provider, config.model, agentSettings.temperature(), agentSettings.topP(), agentSettings.maxTokens(), agentSettings.maxRounds(), agentSettings.maxToolCalls(), agentSettings.keepSessionAlive(), agentSettings.reasoningEffort(), agentSettings.effectiveUserInstructions(context))
                                        : new OceanAgentConversation(config.provider, config.model, localSettings.temperature, localSettings.topP, localSettings.maxTokens,
                                                agentSettings.maxRounds(), agentSettings.maxToolCalls(), localSettings.keepContext, "default", agentSettings.userInstructions())
                                                .withLocalTools(localSettings.tools);
                                conversation.withExtraTools(extraTools);
                                conversationDigest = digest;
                            }
                            status(callback, "Working with " + config.model + "…");
                            result = conversation.run(text, body -> { CrashSurvival.mark("PROVIDER_REQUEST"); JSONObject reply=send(config,body); CrashSurvival.mark("PROVIDER_RESPONSE_RECEIVED"); return reply; }, (name, args) -> {
                            CrashSurvival.mark("EXECUTE_AGENT_TOOL");
                            if (OceanConnectedToolBridge.handles(name)) {
                                return runRuntimeTool("Connected tool", name, callback,
                                        () -> OceanConnectedToolBridge.execute(context, name, args));
                            }
                            if (mcpClientManager.isMcpTool(name)) {
                                return runRuntimeTool("MCP tool", name, callback, () -> {
                                    try {
                                        String output = mcpClientManager.callTool(name, args);
                                        try {
                                            return new JSONObject(output);
                                        } catch (Exception ignored) {
                                            return new JSONObject().put("output", output).put("exit_code", 0);
                                        }
                                    } catch (Exception e) {
                                        throw new IOException("MCP tool execution failed: " + e.getMessage(), e);
                                    }
                                });
                            }
                            if (name.equals("open_terminal")) { if(!pluginConnected("terminal")) throw new IOException("Ocean Terminal plugin is disconnected."); return openTerminal(callback); }
                            if (name.equals("dispatch_android_app")) {
                                return runRuntimeTool("App messaging", name, callback, () -> studio.ocean.app.device.DeviceControlService.execute(context, name, args));
                            }
                            if (name.equals("device_status") || name.equals("list_android_apps") || name.equals("open_android_app") || name.equals("inspect_android_screen") || name.equals("capture_android_screen") || name.equals("interact_android_screen")) {
                                if(!pluginConnected("device")) throw new IOException("Device Access plugin is disconnected.");
                                return runRuntimeTool("Device control", name, callback, () -> studio.ocean.app.device.DeviceControlService.execute(context,name,args));
                            }
                            if (name.equals("list_runtime_ports")) { if(!pluginConnected("runtime")) throw new IOException("Runtime Ports plugin is disconnected."); return runRuntimeTool("Runtime ports", "Scan Ocean listeners", callback, RuntimePortsActivity::listForAgent); }
                            if (name.equals("open_runtime_port")) { if(!pluginConnected("runtime")) throw new IOException("Runtime Ports plugin is disconnected."); return runRuntimeTool("Open runtime port", "localhost:" + args.getInt("port"), callback,
                                    () -> RuntimePortsActivity.openForAgent(context, args.getInt("port"), args.optString("path", "/"))); }
                            if (name.equals("interact_runtime_page")) { if(!pluginConnected("runtime")) throw new IOException("Runtime Ports plugin is disconnected."); return runRuntimeTool("Runtime page", args.getString("action"), callback,
                                    () -> RuntimePortsActivity.interactForAgent(args)); }
                            if(name.equals("list_ocean_plugins")){
                                return runRuntimeTool("Ocean plugins","List registered plugins",callback,()->OceanPluginRuntime.list(context));
                            }
                            if(name.equals("run_ocean_plugin")){
                                if(!pluginConnected("terminal")) throw new IOException("Ocean Terminal plugin is disconnected.");
                                OceanPluginRuntime.Plugin plugin=OceanPluginRuntime.resolveConnected(context,args.getString("id"));
                                return runRegisteredPlugin(plugin,args.optString("input",""),callback);
                            }
                            if(name.equals("ocean_forge")){
                                OceanForgeInstaller.ensure(context);
                                if(!pluginConnected("terminal")) throw new IOException("Ocean Terminal plugin is disconnected.");
                                String action=args.getString("action");
                                if(action.equals("seed")) OceanForgeInstaller.ensureSourceBundle(context);
                                String shellAction=action.equals("bootstrap_sdk")?"bootstrap-sdk":action;
                                String commandText="ocean-forge "+shellAction;
                                if(action.equals("checkpoint")&&args.has("label")) commandText+=" "+shellQuote(args.getString("label"));
                                int timeout=(action.equals("build")||action.equals("test")||action.equals("bootstrap")||action.equals("bootstrap_sdk"))?3600:(action.equals("seed")?300:120);
                                return runTerminal(commandText,null,timeout,callback);
                            }
                            if(name.equals("ocean_forge_workspace")){
                                return runRuntimeTool("Forge workspace",args.getString("action"),callback,
                                        () -> OceanForgeWorkspace.execute(context,args));
                            }
                            if(!pluginConnected("terminal")) throw new IOException("Ocean Terminal plugin is disconnected.");
                            return runTerminal(args.getString("command"), args.optString("cwd", null), args.optInt("timeout_seconds", agentSettings.commandTimeoutSeconds()), callback);
                        }, thought -> status(callback, thought));
                        }
                    }
                }
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                String response = result;
                if (response == null || response.trim().isEmpty()) response = "Agent completed without a text response.";
                final String safeResponse = response;
                mainHandler.post(() -> callback.onResponse(safeResponse));
            } catch (Exception error) {
                boolean stopped = error instanceof InterruptedException || Thread.currentThread().isInterrupted();
                String detail = stopped ? "Stopped. Commands that already finished are shown above." : OceanAgentConversation.safeMessage(error);
                mainHandler.post(() -> callback.onError(detail));
            } finally {
                worker = null;
                running.set(false);
            }
        }, "ocean-agent");
        worker.start();
    }

    private void status(AgentCallback callback, String text) { mainHandler.post(() -> callback.onThought(text)); }
    private OceanModelConfig configuredModel() {
        return new OceanModelConfig(byokManager.getProvider(), byokManager.getModel(), byokManager.getApiKey(), byokManager.getBaseUrl());
    }
    public void testConnection(ConnectionCallback callback) {
        final String digest = byokManager.configurationDigest();
        new Thread(() -> {
            try {
                OceanModelConfig config = configuredModel();
                new OceanAgentConversation(config.provider, config.model).testConnection(body -> send(config, body));
                mainHandler.post(() -> {
                    if (!digest.equals(byokManager.configurationDigest())) { callback.onFailure("Settings changed during the test. Test the current settings again."); return; }
                    byokManager.markVerified(digest);
                    callback.onSuccess();
                });
            } catch (Exception error) {
                mainHandler.post(() -> callback.onFailure(OceanAgentConversation.safeMessage(error)));
            }
        }, "ocean-byok-test").start();
    }

    public void testProviderConnection(ProviderConnection conn, ConnectionCallback callback) {
        providerExecutionEngine.testConnection(conn, callback);
    }

    private JSONObject send(OceanModelConfig config, JSONObject body) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        studio.ocean.app.providers.state.CredentialRecord openAiRecord = credentialVault.retrieveRecord("openai");
        boolean planOAuth = config.provider.equals("openai") && openAiRecord != null
                && config.apiKey.equals(openAiRecord.accessToken);
        String endpoint = planOAuth ? studio.ocean.app.providers.auth.OpenAiDirectAuthAdapter.RESPONSES_ENDPOINT : config.endpoint();
        if (planOAuth) body = studio.ocean.app.providers.auth.OpenAiResponses.request(body);
        boolean localOllama = false;
        if (config.provider.equals("local")) {
            studio.ocean.app.models.local.LocalModelManager local = studio.ocean.app.models.local.LocalModelManager.getInstance(context);
            body = local.prepareAgentRequest(config.model, body);
            localOllama = local.isOllamaRuntime();
            if (localOllama) endpoint = config.baseUrl.replaceAll("/v1$", "") + "/api/chat";
        }
        HttpURLConnection conn = (HttpURLConnection) (config.provider.equals("local") || config.provider.equals("gateway")
                ? new URL(endpoint).openConnection(java.net.Proxy.NO_PROXY)
                : new URL(endpoint).openConnection());
        // Never forward a saved API key to a redirect target.
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        if (config.provider.equals("google")) {
            if (config.apiKey.startsWith("AIza")) conn.setRequestProperty("x-goog-api-key", config.apiKey);
            else conn.setRequestProperty("Authorization", "Bearer " + config.apiKey);
        } else if (config.provider.equals("anthropic")) {
            conn.setRequestProperty("x-api-key", config.apiKey);
            conn.setRequestProperty("anthropic-version", "2023-06-01");
        } else if (config.provider.equals("local")) {
            if (config.apiKey != null && !config.apiKey.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + config.apiKey);
            }
        } else conn.setRequestProperty("Authorization", "Bearer " + config.apiKey);
        conn.setConnectTimeout(agentSettings.connectTimeoutMs());
        conn.setReadTimeout(config.provider.equals("local") ? Math.max(300000, agentSettings.readTimeoutMs())
                : agentSettings.antiTimeout()?agentSettings.readTimeoutMs():Math.min(agentSettings.readTimeoutMs(),60000));
        conn.setDoOutput(true);
        boolean agentRequest = Thread.currentThread() == worker;
        if (agentRequest) activeConnection = conn;
        try {
            try (OutputStream out = conn.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (stream != null) try (InputStream input = stream) {
                byte[] buffer = new byte[8192]; int length;
                while ((length = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (bytes.size() + length > 2 * 1024 * 1024) throw new IOException("Provider response exceeded the size limit");
                    bytes.write(buffer, 0, length);
                }
            }
            String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            if (code < 200 || code >= 300) {
                String detail = text;
                try { detail = new JSONObject(text).getJSONObject("error").optString("message", text); } catch (Exception ignored) {}
                if (!config.apiKey.isEmpty()) detail = detail.replace(config.apiKey, "[redacted]");
                if (detail.length() > 600) detail = detail.substring(0, 600);
                if (code == 404) detail += " Check the model ID in BYOK Models & APIs; a provider name such as google is not a model ID.";
                throw new IOException("Provider HTTP " + code + ": " + detail);
            }
            return planOAuth ? studio.ocean.app.providers.auth.OpenAiResponses.reply(text)
                    : localOllama ? studio.ocean.app.models.local.LocalInferenceProtocol.ollamaReply(new JSONObject(text)) : new JSONObject(text);
        } finally {
            if (agentRequest) activeConnection = null;
            conn.disconnect();
        }
    }

    private JSONObject runRegisteredPlugin(OceanPluginRuntime.Plugin plugin,String input,AgentCallback callback)throws Exception{
        if(input==null)input="";
        if(input.length()>32768)throw new IllegalArgumentException("Plugin input exceeds 32768 characters");
        File dir=new File(context.getCacheDir(),"ocean-plugin-input");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Could not create plugin input directory");
        File file=File.createTempFile("input-",".txt",dir);
        file.setReadable(false,false);file.setWritable(false,false);
        file.setReadable(true,true);file.setWritable(true,true);
        try{
            try(FileOutputStream out=new FileOutputStream(file,false)){
                out.write(input.getBytes(StandardCharsets.UTF_8));out.flush();out.getFD().sync();
            }
            String command=shellQuote(plugin.executable.getAbsolutePath())+" < "+shellQuote(file.getAbsolutePath());
            return runTerminal(command,null,agentSettings.commandTimeoutSeconds(),callback);
        }finally{file.delete();}
    }

    private boolean pluginConnected(String id) { return context.getSharedPreferences("ocean_plugin_state",Context.MODE_PRIVATE).getBoolean("connected_"+id,true); }
    private static String shellQuote(String value){ return "'"+value.replace("'","'\\''")+"'"; }

    private JSONObject openTerminal(AgentCallback callback) throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        Throwable[] failure = new Throwable[1];
        mainHandler.post(() -> {
            callback.onToolStart("Open terminal", "Ocean Terminal");
            try { context.startActivity(new Intent(context, OceanTerminalActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (Exception error) { failure[0] = error; }
            callback.onToolComplete(failure[0] == null ? 0 : -1);
            ready.countDown();
        });
        if (!ready.await(10, TimeUnit.SECONDS)) throw new IOException("The terminal screen did not respond");
        if (failure[0] != null) throw new IOException("Could not open terminal", failure[0]);
        return new JSONObject().put("opened", true).put("exit_code", 0);
    }

    private interface RuntimeAction { JSONObject run() throws Exception; }
    private JSONObject runRuntimeTool(String name, String detail, AgentCallback callback, RuntimeAction action) throws Exception {
        mainHandler.post(() -> callback.onToolStart(name, detail));
        int exit = -1;
        try {
            JSONObject result = action.run();
            exit = result.has("error") ? -1 : result.optInt("exit_code", 0);
            JSONObject visible = new JSONObject(result.toString()); visible.remove("image_base64");
            String output = visible.toString();
            if (output.length() > 12000) output = output.substring(0, 12000) + "…";
            String finalOutput = output;
            mainHandler.post(() -> callback.onToolOutput(finalOutput));
            return result;
        } finally {
            int finalExit = exit;
            mainHandler.post(() -> callback.onToolComplete(finalExit));
        }
    }

    /** A worker awaits results; service callbacks and all UI events stay on the main thread. */
    private JSONObject runTerminal(String command, String cwd, int timeoutSeconds, AgentCallback callback) throws Exception {
        OceanAgentConversation.validateTool("run_terminal_command", new JSONObject().put("command", command).put("timeout_seconds", timeoutSeconds));
        CountDownLatch completed = new CountDownLatch(1);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicBoolean disposed = new AtomicBoolean();
        boolean[] bound = {false}, truncated = {false};
        int[] exitCode = {-1};
        Throwable[] failure = new Throwable[1];
        OceanTerminalRuntimeService.CommandHandle[] handle = {null};
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (disposed.get()) return;
                try {
                    OceanTerminalRuntimeService service = ((OceanTerminalRuntimeService.LocalBinder) binder).service();
                    handle[0] = service.requestCommand(command, cwd, timeoutSeconds, new OceanTerminalRuntimeService.CommandCallback() {
                        @Override public void onOutput(byte[] bytes, int length) {
                            if (disposed.get()) return;
                            int keep = Math.min(length, Math.max(0, 32768 - output.size()));
                            output.write(bytes, 0, keep);
                            if (keep < length) truncated[0] = true;
                            if (keep > 0) { String chunk = new String(bytes, 0, keep, StandardCharsets.UTF_8); mainHandler.post(() -> callback.onToolOutput(chunk)); }
                        }
                        @Override public void onExit(int code) { exitCode[0] = code; completed.countDown(); }
                        @Override public void onFailure(Throwable error) { failure[0] = error; completed.countDown(); }
                    });
                } catch (Exception error) { failure[0] = error; completed.countDown(); }
            }
            @Override public void onServiceDisconnected(ComponentName name) { failure[0] = new IOException("Terminal service disconnected"); completed.countDown(); }
            @Override public void onNullBinding(ComponentName name) { failure[0] = new IOException("Terminal service unavailable"); completed.countDown(); }
            @Override public void onBindingDied(ComponentName name) { failure[0] = new IOException("Terminal service binding ended"); completed.countDown(); }
        };
        mainHandler.post(() -> {
            if (disposed.get()) return;
            callback.onToolStart("Terminal", command);
            try {
                Intent intent = new Intent(context, OceanTerminalRuntimeService.class);
                bound[0] = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
                if (!bound[0]) throw new IOException("Ocean Terminal service is unavailable");
            } catch (Exception error) { failure[0] = error; completed.countDown(); }
        });
        try {
            if (!completed.await(timeoutSeconds + 15L, TimeUnit.SECONDS)) throw new IOException("Terminal did not complete before its deadline");
            if (failure[0] != null) throw new IOException("Terminal: " + OceanAgentConversation.safeMessage(failure[0]));
            String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
            if (truncated[0]) text += "\n[Output truncated to 32 KiB]";
            JSONObject result = new JSONObject().put("command", command).put("output", text)
                    .put("exit_code", exitCode[0]).put("output_truncated", truncated[0]);
            if (handle[0] != null && handle[0].timedOut()) result.put("timed_out", true).put("error", "Command exceeded " + timeoutSeconds + " seconds and was stopped");
            return result;
        } catch (InterruptedException error) { exitCode[0] = 130; throw error; }
        finally {
            disposed.set(true);
            int code = exitCode[0];
            mainHandler.post(() -> {
                if (handle[0] != null) handle[0].cancel();
                if (bound[0]) { context.unbindService(connection); bound[0] = false; }
                callback.onToolComplete(code);
            });
        }
    }
}
