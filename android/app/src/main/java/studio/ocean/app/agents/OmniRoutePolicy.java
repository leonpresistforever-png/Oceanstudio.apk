package studio.ocean.app.agents;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.List;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.router.SmartRouter;

/**
 * OmniRoute policy layer over existing SmartRouter.
 * Never silently swaps an explicitly selected Lead Agent / pinned provider unless allowFallback is true.
 * Never routes chat/LLM calls through scraped browser cookies or non-LLM tool providers.
 * Reports exact unavailability reasons honestly (no fake quota numbers or mock fallbacks).
 */
public final class OmniRoutePolicy {
    public static final class Outcome {
        @Nullable public final SmartRouter.RouteDecision decision;
        @NonNull public final String rationale;
        public final boolean usedFallback;
        @Nullable public final String error;

        public Outcome(@Nullable SmartRouter.RouteDecision decision, @NonNull String rationale,
                       boolean usedFallback, @Nullable String error) {
            this.decision = decision;
            this.rationale = rationale;
            this.usedFallback = usedFallback;
            this.error = error;
        }

        public boolean ok() { return decision != null; }
    }

    private final SmartRouter baseRouter = new SmartRouter();

    @NonNull
    public Outcome resolveForAgent(@NonNull List<ProviderConnection> connections,
                                   @NonNull AgentProfile agent,
                                   @Nullable String globalPreferredProvider,
                                   @Nullable String globalPreferredModel,
                                   boolean allowFallback) {
        String pinnedProvider = (agent.providerId != null && !agent.providerId.trim().isEmpty())
                ? agent.providerId.trim()
                : (globalPreferredProvider == null ? "" : globalPreferredProvider.trim());
        String pinnedModel = (agent.model != null && !agent.model.trim().isEmpty())
                ? agent.model.trim()
                : (globalPreferredModel == null ? "" : globalPreferredModel.trim());

        // Strict pin check first: never silently override an explicit selection.
        if (!pinnedProvider.isEmpty()) {
            ProviderConnection exact = null;
            for (ProviderConnection c : connections) {
                if (c != null && pinnedProvider.equalsIgnoreCase(c.providerId)) {
                    exact = c;
                    break;
                }
            }
            if (exact == null) {
                if (!allowFallback) {
                    return new Outcome(null, "Pinned provider '" + pinnedProvider + "' is not connected",
                            false, "Selected provider '" + pinnedProvider + "' is disconnected. Reconnect it in Providers or enable Route Fallback in Agent Control Center.");
                }
            } else if (exact.status != ConnectionStatus.CONNECTED) {
                if (!allowFallback) {
                    return new Outcome(null, "Pinned provider '" + pinnedProvider + "' status=" + exact.status,
                            false, "Selected provider '" + pinnedProvider + "' is currently " + exact.status + ". Route Fallback is disabled.");
                }
            } else if (!SmartRouter.isChatCapable(exact)) {
                if (!allowFallback) {
                    return new Outcome(null, "Pinned provider '" + pinnedProvider + "' is not chat-capable",
                            false, "Provider '" + pinnedProvider + "' cannot execute LLM chat completions (tool-only or browser-cookie session). Choose an official API-Key/OAuth/CLI model.");
                }
            } else {
                String model = !pinnedModel.isEmpty() ? pinnedModel
                        : (exact.selectedModel != null && !exact.selectedModel.isEmpty() ? exact.selectedModel : "default");
                SmartRouter.RouteDecision dec = new SmartRouter.RouteDecision(exact, model,
                        "OmniRoute matched explicit selection for " + agent.displayName + ": " + exact.providerId + " · " + model);
                return new Outcome(dec, dec.rationale, false, null);
            }
        }

        // Automatic routing or permitted fallback among CONNECTED chat-capable providers only.
        SmartRouter.RouteDecision auto = baseRouter.selectRoute(connections, false, false, true, null, false);
        if (auto == null) {
            return new Outcome(null, "No CONNECTED chat-capable provider available",
                    false, "No eligible connected AI provider available. Connect an official provider (OAuth, Device Code, API Key, CLI, or Local Model) in Providers.");
        }
        boolean fellBack = !pinnedProvider.isEmpty() && !pinnedProvider.equalsIgnoreCase(auto.connection.providerId);
        String reason = fellBack
                ? "OmniRoute fallback (permitted by user): '" + pinnedProvider + "' unavailable, using " + auto.connection.providerId + " · " + auto.selectedModel
                : "OmniRoute auto-selected " + auto.connection.providerId + " · " + auto.selectedModel;
        return new Outcome(new SmartRouter.RouteDecision(auto.connection, auto.selectedModel, reason), reason, fellBack, null);
    }
}
