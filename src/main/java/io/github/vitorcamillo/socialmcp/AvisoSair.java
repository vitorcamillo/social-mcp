package io.github.vitorcamillo.socialmcp;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.selenium.javaDriverless.types.Target;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Durante um goto pedido pelo lote, confirma o aviso "Sair do site?" (beforeunload). Sem resposta
 * ele prende a aba e nem script roda (TikTok Studio, 31/12/2026). Alert/confirm/prompt ficam
 * como estao: decidir por eles nao faz parte de navegar.
 */
final class AvisoSair implements AutoCloseable {
    private static final String EVENTO = "Page.javascriptDialogOpening";
    private static final float CMD_TIMEOUT_S = 5f;
    private final Target target;
    private final Consumer<JsonNode> listener = this::aoAbrir;

    AvisoSair(Target target) throws Exception {
        this.target = target;
        target.addCdpListener(EVENTO, listener).get(5, TimeUnit.SECONDS);
        target.executeCdpCmd("Page.enable", Map.of(), CMD_TIMEOUT_S).get(6, TimeUnit.SECONDS);
    }

    private void aoAbrir(JsonNode params) {
        if (!"beforeunload".equals(params.path("type").asText(""))) return;
        target.executeCdpCmd("Page.handleJavaScriptDialog", Map.of("accept", true), CMD_TIMEOUT_S)
                .whenComplete((r, e) -> {
                    if (e != null) System.err.println("[social-mcp] aviso de saida sem resposta: " + e);
                });
    }

    /** Nao lanca: a pagina ja abriu, e falha na limpeza nao pode virar falha do goto. */
    @Override public void close() {
        target.removeCdpListener(EVENTO, listener).whenComplete((r, e) -> {
            if (e != null) System.err.println("[social-mcp] aviso de saida: escuta nao removida: " + e);
        });
    }
}
