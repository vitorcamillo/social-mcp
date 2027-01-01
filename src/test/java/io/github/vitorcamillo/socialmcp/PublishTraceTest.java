package io.github.vitorcamillo.socialmcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class PublishTraceTest {
    private static final String TEXT = "texto aprovado";

    private static final class FakeCdp implements PublishTrace.Cdp {
        final Map<String, Consumer<JsonNode>> listeners = new HashMap<>();
        final List<String> added = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        final CountDownLatch bodyRequested = new CountDownLatch(1);
        volatile JsonNode response = Json.obj().put("body", "{\"media_id\":\"media_123\"}")
                .put("base64Encoded", false);
        volatile JsonNode requestPostData = Json.obj().put("postData", "");
        volatile boolean failAdd;
        volatile boolean failRemove;
        volatile boolean failBody;
        volatile boolean failPostData;
        volatile boolean removeAtrasado;
        volatile CompletableFuture<Void> removePendente;

        @Override public CompletableFuture<Void> addCdpListener(String event, Consumer<JsonNode> listener) {
            if (failAdd && event.equals("Network.responseReceived")) return failed();
            listeners.put(event, listener);
            added.add(event);
            return completed();
        }

        @Override public CompletableFuture<Void> removeCdpListener(String event, Consumer<JsonNode> listener) {
            removed.add(event);
            listeners.remove(event, listener);
            CompletableFuture<Void> pendente = removePendente;
            if (pendente != null) {
                // so o 1o listener fica pendurado; os demais limpam na hora
                removePendente = null;
                return pendente;
            }
            if (removeAtrasado) {
                // future ainda pendente quando o close espera: e ai que o get olha a interrupcao
                return CompletableFuture.runAsync(() -> {}, CompletableFuture.delayedExecutor(30, TimeUnit.MILLISECONDS));
            }
            return failRemove ? failed() : completed();
        }

        @Override public CompletableFuture<JsonNode> executeCdpCmd(String command, Map<String, Object> params, Float timeout) {
            if (command.equals("Network.getResponseBody")) {
                bodyRequested.countDown();
                if (failBody) return CompletableFuture.failedFuture(new IllegalStateException("fake failure"));
                return CompletableFuture.completedFuture(response);
            }
            if (command.equals("Network.getRequestPostData")) {
                if (failPostData) return CompletableFuture.failedFuture(new IllegalStateException("fake failure"));
                return CompletableFuture.completedFuture(requestPostData);
            }
            return CompletableFuture.completedFuture(Json.obj());
        }

        void emit(String event, String json) { listeners.get(event).accept(Json.parse(json)); }
        void publicationRequest(String id, String url, String method, String body) {
            ObjectNode p = Json.obj();
            p.put("requestId", id);
            ObjectNode request = p.putObject("request");
            request.put("url", url);
            request.put("method", method);
            request.put("postData", body);
            emit("Network.requestWillBeSent", p.toString());
        }
        void response(String id, int status) {
            emit("Network.responseReceived", "{\"requestId\":\"" + id + "\",\"response\":{\"status\":" + status + "}}");
            emit("Network.loadingFinished", "{\"requestId\":\"" + id + "\"}");
        }
        void publicationRequestSemCorpo(String id, String url) {
            ObjectNode p = Json.obj();
            p.put("requestId", id);
            ObjectNode request = p.putObject("request");
            request.put("url", url);
            request.put("method", "POST");
            request.put("hasPostData", true);
            emit("Network.requestWillBeSent", p.toString());
        }
        boolean awaitBody() throws InterruptedException { return bodyRequested.await(1, TimeUnit.SECONDS); }
    }

    private static <T> CompletableFuture<T> completed() { return CompletableFuture.completedFuture(null); }
    private static <T> CompletableFuture<T> failed() {
        return CompletableFuture.failedFuture(new IllegalStateException("fake failure"));
    }

    private static void waitForId(PublishTrace trace, String id) throws InterruptedException {
        CountDownLatch captured = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            if (trace.ids().contains(id)) {
                captured.countDown();
                break;
            }
            Thread.yield();
        }
        assertTrue(captured.await(1, TimeUnit.SECONDS), "ID nao processado dentro do prazo");
    }

    private PublishTrace start(FakeCdp cdp) { return PublishTrace.start(cdp, "instagram", TEXT); }

    @Test
    void capturaSomentePostHostTextoAprovadoEResposta2xxEProvaIdForaDoDom() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.publicationRequest("bad-host", "https://instagram.com.evil.test/api", "POST", TEXT);
        cdp.publicationRequest("bad-text", "https://www.instagram.com/api", "POST", "outro texto");
        cdp.publicationRequest("bad-method", "https://instagram.com/api", "PUT", TEXT);
        cdp.publicationRequest("redirect", "https://instagram.com/api", "POST", TEXT);
        cdp.emit("Network.requestWillBeSent", "{\"requestId\":\"redirect\",\"redirectResponse\":{},\"request\":{\"url\":\"https://instagram.com/api\",\"method\":\"POST\",\"postData\":\"texto aprovado\"}}");
        cdp.publicationRequest("http-fail", "https://www.instagram.com/api", "POST", TEXT);
        cdp.response("http-fail", 503);
        cdp.publicationRequest("valid", "https://www.instagram.com/api", "POST", "text=texto%20aprovado");
        cdp.response("valid", 201);

        assertTrue(cdp.awaitBody());
        // A completion latch is signalled from the executor request; the returned body is already available.
        waitForId(trace, "media_123");
        assertEquals(Set.of("media_123"), trace.ids());
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("id-antigo-do-dom"));
        assertDoesNotThrow(() -> trace.assertMatched("media_123"));
        trace.close();
    }

    @Test
    void capturaIdDeBodyBase64EAplicaXssiConhecido() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", java.util.Base64.getEncoder().encodeToString(
                ")]}'\n{\"videoId\":\"vid_42\",\"id\":\"ignored\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .put("base64Encoded", true);
        PublishTrace trace = PublishTrace.start(cdp, "youtube", TEXT);
        cdp.publicationRequest("yt", "https://youtube.com/upload", "POST", "caption=" + TEXT);
        cdp.response("yt", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "vid_42");
        assertEquals(Set.of("vid_42"), trace.ids());
        trace.close();
    }

    @Test
    void aplicaXssiForDoFacebook() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "for(;;);{\"id\":\"ignored\",\"page_id\":\"fb_7\"}").put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "facebook", TEXT);
        cdp.publicationRequest("fb", "https://www.facebook.com/api", "POST", TEXT);
        cdp.response("fb", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "fb_7");
        assertEquals(Set.of("fb_7"), trace.ids());
        trace.close();
    }

    @Test
    void aplicaPrefixoFacebookComEspacoSemPontoEVirgula() throws Exception {
        for (String prefix : List.of("for (;;);", "for (;;)", "for(;;)")) {
            FakeCdp cdp = new FakeCdp();
            cdp.response = Json.obj().put("body", prefix + "{\"page_id\":\"fb_space\"}").put("base64Encoded", false);
            PublishTrace trace = PublishTrace.start(cdp, "fb", TEXT);
            cdp.publicationRequest("fb", "https://facebook.com/api", "POST", TEXT);
            cdp.response("fb", 200);
            assertTrue(cdp.awaitBody());
            waitForId(trace, "fb_space");
            assertEquals(Set.of("fb_space"), trace.ids());
            trace.close();
        }
    }

    @Test
    void jsonMalformadoSaturacaoErroDeCleanupEExpiracaoInvalidamTrace() throws Exception {
        FakeCdp malformed = new FakeCdp();
        malformed.response = Json.obj().put("body", "not-json").put("base64Encoded", false);
        PublishTrace bad = start(malformed);
        malformed.publicationRequest("malformed", "https://instagram.com/api", "POST", TEXT);
        malformed.response("malformed", 200);
        assertTrue(malformed.awaitBody());
        // The malformed response is processed asynchronously and invalidates rather than partially matching.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            try {
                bad.assertMatched("media_123");
            } catch (IllegalStateException expected) {
                break;
            } catch (IllegalArgumentException notProcessedYet) {
                Thread.yield();
            }
        }
        assertThrows(IllegalStateException.class, () -> bad.assertMatched("media_123"));
        bad.close();

        FakeCdp flooded = new FakeCdp();
        PublishTrace full = start(flooded);
        for (int i = 0; i < 33; i++) flooded.publicationRequest("r" + i,
                "https://instagram.com/api", "POST", TEXT);
        assertThrows(IllegalStateException.class, () -> full.assertMatched("anything"));
        full.close();

        FakeCdp cleanup = new FakeCdp();
        cleanup.failAdd = true;
        assertThrows(IllegalStateException.class, () -> start(cleanup));
        assertEquals(2, cleanup.removed.size(), "remove listeners registered antes da falha");

        FakeCdp expiring = new FakeCdp();
        AtomicLong now = new AtomicLong(10);
        PublishTrace ttl = PublishTrace.start(expiring, "ig", TEXT, now::get);
        now.set(1_200_009);
        assertThrows(IllegalArgumentException.class, () -> ttl.assertMatched("x"));
        now.set(1_200_010);
        assertThrows(IllegalStateException.class, () -> ttl.assertMatched("x"));
        ttl.close();
    }

    @Test
    void closeInterrompidoLimpaTodosListenersEPreservaFlag() {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.removeAtrasado = true;
        Thread.currentThread().interrupt();
        boolean preservou;
        try {
            trace.close();
        } finally {
            preservou = Thread.interrupted();
        }
        assertTrue(preservou, "close nao pode engolir a flag de interrupcao");
        assertEquals(3, cdp.removed.size());
        assertTrue(cdp.listeners.isEmpty());
    }

    @Test
    void interrupcaoDuranteCloseVoltaParaQuemChamou() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.removePendente = new CompletableFuture<>();
        Object[] fim = new Object[2];
        Thread t = new Thread(() -> {
            try {
                trace.close();
                fim[0] = "close retornou sem falha";
            } catch (Throwable e) {
                fim[0] = e;
            }
            fim[1] = Thread.currentThread().isInterrupted();
        });
        t.start();
        // so interrompe com a thread parada no get do 1o listener (unico ponto que espera no close)
        for (int i = 0; i < 200 && t.getState() != Thread.State.TIMED_WAITING; i++) Thread.sleep(10);
        assertEquals(Thread.State.TIMED_WAITING, t.getState());
        t.interrupt();
        t.join(2_000);
        assertFalse(t.isAlive());
        // o listener cuja espera foi interrompida conta como falha de limpeza
        assertInstanceOf(IllegalStateException.class, fim[0]);
        assertEquals(3, cdp.removed.size());
        assertEquals(true, fim[1], "interrupcao no meio do close deveria voltar para quem chamou");
    }

    @Test
    void cleanupFalhaAindaTentaTodosListenersECloseConcorrenteNaoReabreCaptura() {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        Consumer<JsonNode> callback = cdp.listeners.get("Network.requestWillBeSent");
        CountDownLatch invoke = new CountDownLatch(1);
        Thread callbackThread = new Thread(() -> {
            try {
                invoke.await();
                callback.accept(Json.parse("{\"requestId\":\"late\",\"request\":{\"url\":\"https://instagram.com/api\",\"method\":\"POST\",\"postData\":\"texto aprovado\"}}"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        callbackThread.start();
        cdp.failRemove = true;
        assertThrows(IllegalStateException.class, trace::close);
        invoke.countDown();
        try { callbackThread.join(1_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); fail(e); }
        assertFalse(callbackThread.isAlive());
        assertEquals(3, cdp.removed.size());
        assertTrue(cdp.listeners.isEmpty());
        assertThrows(IllegalStateException.class, () -> trace.assertMatched("id"));
    }

    private static void assertNadaCapturadoComEventosCompletos(FakeCdp cdp, PublishTrace trace)
            throws InterruptedException {
        assertFalse(cdp.bodyRequested.await(400, TimeUnit.MILLISECONDS),
                "nenhum corpo deveria ser buscado para requisicao rejeitada");
        assertTrue(trace.ids().isEmpty(), "IDs nao deveriam ser capturados");
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("media_123"));
    }

    @Test
    void rejeitaPostEmHostnameDeTerceiroSemSubstringDaRede() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.publicationRequest("evil", "https://evil.example.org/api/publish", "POST", TEXT);
        cdp.response("evil", 200);
        cdp.publicationRequest("evil2", "https://attacker.test/publish", "POST", TEXT);
        cdp.response("evil2", 200);
        assertNadaCapturadoComEventosCompletos(cdp, trace);
        trace.close();
    }

    @Test
    void rejeitaTextoSemAprovadoEmPlainJsonEUrlencoded() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.publicationRequest("plain-ruim", "https://www.instagram.com/api", "POST", "outro texto qualquer");
        cdp.response("plain-ruim", 200);
        cdp.publicationRequest("json-ruim", "https://www.instagram.com/api", "POST",
                "{\"caption\":\"outro texto qualquer\"}");
        cdp.response("json-ruim", 200);
        cdp.publicationRequest("form-ruim", "https://www.instagram.com/api", "POST", "text=outro%20texto%20qualquer");
        cdp.response("form-ruim", 200);
        assertNadaCapturadoComEventosCompletos(cdp, trace);
        trace.close();
    }

    @Test
    void aceitaHostExatoESubdominioERejeitaPrefixoMalicioso() throws Exception {
        FakeCdp exact = new FakeCdp();
        PublishTrace exactTrace = start(exact);
        exact.publicationRequest("exact", "https://instagram.com/api", "POST", TEXT);
        exact.response("exact", 200);
        assertTrue(exact.awaitBody());
        waitForId(exactTrace, "media_123");
        assertEquals(Set.of("media_123"), exactTrace.ids());
        assertDoesNotThrow(() -> exactTrace.assertMatched("media_123"));
        exactTrace.close();

        FakeCdp sub = new FakeCdp();
        PublishTrace subTrace = start(sub);
        sub.publicationRequest("sub", "https://www.instagram.com/api", "POST", TEXT);
        sub.response("sub", 200);
        assertTrue(sub.awaitBody());
        waitForId(subTrace, "media_123");
        assertEquals(Set.of("media_123"), subTrace.ids());
        subTrace.close();

        FakeCdp malicious = new FakeCdp();
        PublishTrace maliciousTrace = start(malicious);
        malicious.publicationRequest("prefix", "https://instagram.com.evil.test/api", "POST", TEXT);
        malicious.response("prefix", 200);
        malicious.publicationRequest("sufixo", "https://evilinstagram.com/api", "POST", TEXT);
        malicious.response("sufixo", 200);
        assertNadaCapturadoComEventosCompletos(malicious, maliciousTrace);
        maliciousTrace.close();
    }

    @Test
    void capturaTextoAprovadoEmPlainJsonEUrlencodedComUnicode() throws Exception {
        FakeCdp plain = new FakeCdp();
        PublishTrace plainTrace = start(plain);
        plain.publicationRequest("plain", "https://www.instagram.com/api", "POST", TEXT);
        plain.response("plain", 200);
        assertTrue(plain.awaitBody());
        waitForId(plainTrace, "media_123");
        assertEquals(Set.of("media_123"), plainTrace.ids());
        plainTrace.close();

        FakeCdp json = new FakeCdp();
        PublishTrace jsonTrace = start(json);
        json.publicationRequest("json", "https://www.instagram.com/api", "POST",
                "{\"caption\":" + Json.write(TEXT) + "}");
        json.response("json", 200);
        assertTrue(json.awaitBody());
        waitForId(jsonTrace, "media_123");
        assertEquals(Set.of("media_123"), jsonTrace.ids());
        jsonTrace.close();

        FakeCdp form = new FakeCdp();
        PublishTrace formTrace = start(form);
        form.publicationRequest("form", "https://www.instagram.com/api", "POST", "text=texto%20aprovado");
        form.response("form", 201);
        assertTrue(form.awaitBody());
        waitForId(formTrace, "media_123");
        assertEquals(Set.of("media_123"), formTrace.ids());
        formTrace.close();

        String quoted = "diz \"oi\" aprovado";
        FakeCdp escaped = new FakeCdp();
        PublishTrace escapedTrace = PublishTrace.start(escaped, "instagram", quoted);
        String jsonBody = "{\"caption\":" + Json.write(quoted) + "}";
        assertFalse(jsonBody.contains(quoted), "pre-condicao: corpo JSON usa forma escapada");
        escaped.publicationRequest("esc", "https://www.instagram.com/api", "POST", jsonBody);
        escaped.response("esc", 200);
        assertTrue(escaped.awaitBody());
        waitForId(escapedTrace, "media_123");
        assertEquals(Set.of("media_123"), escapedTrace.ids());
        escapedTrace.close();

        String unicode = "texto aprovado \u00e9 \u2603";
        FakeCdp uni = new FakeCdp();
        PublishTrace uniTrace = PublishTrace.start(uni, "instagram", unicode);
        uni.publicationRequest("uni", "https://www.instagram.com/api", "POST",
                "{\"caption\":" + Json.write(unicode) + "}");
        uni.response("uni", 200);
        assertTrue(uni.awaitBody());
        waitForId(uniTrace, "media_123");
        assertEquals(Set.of("media_123"), uniTrace.ids());
        uniTrace.close();
    }

    @Test
    void capturaPostBlueskyEFiltraUrisQueNaoSaoPosts() throws Exception {
        FakeCdp create = new FakeCdp();
        create.response = Json.obj().put("body", "{\"uri\":\"at://did:plc:abc123/app.bsky.feed.post/3kabc234xyz22\",\"cid\":\"x\"}")
                .put("base64Encoded", false);
        PublishTrace createTrace = PublishTrace.start(create, "bluesky", TEXT);
        create.publicationRequest("bsky-create", "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.createRecord", "POST",
                "{\"collection\":\"app.bsky.feed.post\",\"record\":{\"text\":\"" + TEXT + "\"}}");
        create.response("bsky-create", 200);
        assertTrue(create.awaitBody());
        waitForId(createTrace, "3kabc234xyz22");
        assertDoesNotThrow(() -> createTrace.assertMatched("3kabc234xyz22"));
        createTrace.close();

        FakeCdp writes = new FakeCdp();
        writes.response = Json.obj().put("body", "{\"results\":[{\"$type\":\"com.atproto.repo.applyWrites#createResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3kpost222aaaa\"}]}")
                .put("base64Encoded", false);
        PublishTrace writesTrace = PublishTrace.start(writes, "bluesky", TEXT);
        writes.publicationRequest("bsky-writes", "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.applyWrites", "POST",
                "{\"writes\":[{\"$type\":\"com.atproto.repo.applyWrites#create\",\"collection\":\"app.bsky.feed.post\",\"value\":{\"text\":\"" + TEXT + "\"}}]}");
        writes.response("bsky-writes", 200);
        assertTrue(writes.awaitBody());
        waitForId(writesTrace, "3kpost222aaaa");
        assertDoesNotThrow(() -> writesTrace.assertMatched("3kpost222aaaa"));
        writesTrace.close();
    }

    @Test
    void correlacionaApplyWritesPorIndiceEExigeCreateCorrespondente() throws Exception {
        String endpoint = "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.applyWrites";
        String create = "{\"$type\":\"com.atproto.repo.applyWrites#create\",\"collection\":\"app.bsky.feed.post\",\"value\":{\"text\":\"" + TEXT + "\"}}";
        String update = "{\"$type\":\"com.atproto.repo.applyWrites#update\",\"collection\":\"app.bsky.feed.post\",\"value\":{\"text\":\"" + TEXT + "\"}}";
        String createResult = "{\"$type\":\"com.atproto.repo.applyWrites#createResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3kcreate222aaa\"}";
        String updateResult = "{\"$type\":\"com.atproto.repo.applyWrites#updateResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3kold222aaa\"}";

        FakeCdp updateCdp = new FakeCdp();
        updateCdp.response = Json.obj().put("body", "{\"results\":[" + updateResult + "]}").put("base64Encoded", false);
        PublishTrace updateTrace = PublishTrace.start(updateCdp, "bluesky", TEXT);
        updateCdp.publicationRequest("update", endpoint, "POST", "{\"writes\":[" + update + "]}");
        updateCdp.response("update", 200);
        assertTrue(updateCdp.awaitBody());
        Thread.sleep(50);
        assertTrue(updateTrace.ids().isEmpty());
        updateTrace.close();

        FakeCdp twoCdp = new FakeCdp();
        String otherText = "texto que nao foi aprovado";
        String createOther = create.replace(TEXT, otherText);
        twoCdp.response = Json.obj().put("body", "{\"results\":[{\"$type\":\"com.atproto.repo.applyWrites#createResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3kother222aaa\"}," + createResult + "]}")
                .put("base64Encoded", false);
        PublishTrace twoTrace = PublishTrace.start(twoCdp, "bluesky", TEXT);
        twoCdp.publicationRequest("two", endpoint, "POST", "{\"writes\":[" + createOther + "," + create + "]}");
        twoCdp.response("two", 200);
        assertTrue(twoCdp.awaitBody());
        waitForId(twoTrace, "3kcreate222aaa");
        assertEquals(Set.of("3kcreate222aaa"), twoTrace.ids());
        twoTrace.close();

        FakeCdp mismatchCdp = new FakeCdp();
        mismatchCdp.response = Json.obj().put("body", "{\"results\":[]}").put("base64Encoded", false);
        PublishTrace mismatchTrace = PublishTrace.start(mismatchCdp, "bluesky", TEXT);
        mismatchCdp.publicationRequest("mismatch", endpoint, "POST", "{\"writes\":[" + create + "]}");
        mismatchCdp.response("mismatch", 200);
        assertTrue(mismatchCdp.awaitBody());
        Thread.sleep(50);
        assertTrue(mismatchTrace.ids().isEmpty());
        mismatchTrace.close();
    }

    /** Ids provados para um post do Bluesky com este texto e este link nos facets. */
    private static Set<String> idsBsky(String aprovado, String enviado, String uri) throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"results\":[{\"$type\":\"com.atproto.repo.applyWrites#createResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3n62ifgczfs2f\"}]}")
                .put("base64Encoded", false);
        ObjectNode post = Json.obj().put("text", enviado);
        post.putArray("facets").addObject().putArray("features").addObject().put("uri", uri);
        ObjectNode corpo = Json.obj();
        corpo.putArray("writes").addObject().put("$type", "com.atproto.repo.applyWrites#create")
                .put("collection", "app.bsky.feed.post").set("value", post);
        try (PublishTrace trace = PublishTrace.start(cdp, "bluesky", aprovado)) {
            cdp.publicationRequest("curto", "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.applyWrites", "POST", Json.write(corpo));
            cdp.response("curto", 200);
            long fim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (trace.ids().isEmpty() && System.nanoTime() < fim) Thread.sleep(10);
            return trace.ids();
        }
    }

    /** Lote b1798812134004-7710bb96: post no ar e conferencia abortada pelo link encurtado. */
    @Test
    void blueskyProvaPostComLinkEncurtadoSoComOEnderecoCerto() throws Exception {
        String url = "https://reservaja.uk/eventos/fiel/corinthians-x-novorizontino-2027-01-09";
        String aprovado = "Voltar à Arena.\n" + url;
        String curto = "Voltar à Arena.\nreservaja.uk/eventos/fiel...";
        assertEquals(Set.of("3n62ifgczfs2f"), idsBsky(aprovado, curto, url));
        assertEquals(Set.of(), idsBsky(aprovado, curto, url + "-outro"));
        assertEquals(Set.of(), idsBsky(aprovado, "Outro texto.\nreservaja.uk/eventos/fiel...", url));
        assertEquals(Set.of(), idsBsky("Voltar à Arena.", "Voltar à", url));
    }

    @Test
    void applyWritesRespeitaLimiteDeDuzentosItens() throws Exception {
        String endpoint = "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.applyWrites";
        String otherText = "texto diferente";
        List<String> writes = new ArrayList<>();
        List<String> results = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            writes.add("{\"$type\":\"com.atproto.repo.applyWrites#create\",\"collection\":\"app.bsky.feed.post\",\"value\":{\"text\":"
                    + Json.write(i >= 199 ? TEXT : otherText) + "}}");
            results.add("{\"$type\":\"com.atproto.repo.applyWrites#createResult\",\"uri\":\"at://did:plc:abc/app.bsky.feed.post/rkey"
                    + i + "\"}");
        }

        FakeCdp oversized = new FakeCdp();
        oversized.response = Json.obj().put("body", "{\"results\":[" + String.join(",", results) + "]}")
                .put("base64Encoded", false);
        PublishTrace oversizedTrace = PublishTrace.start(oversized, "bluesky", TEXT);
        oversized.publicationRequest("bsky-201", endpoint, "POST", "{\"writes\":[" + String.join(",", writes) + "]}");
        oversized.response("bsky-201", 200);
        assertTrue(oversized.awaitBody());
        Thread.sleep(50);
        assertTrue(oversizedTrace.ids().isEmpty());
        assertThrows(IllegalStateException.class, () -> oversizedTrace.assertMatched("rkey200"));
        oversizedTrace.close();

        FakeCdp atLimit = new FakeCdp();
        atLimit.response = Json.obj().put("body", "{\"results\":[" + String.join(",", results.subList(0, 200)) + "]}")
                .put("base64Encoded", false);
        PublishTrace atLimitTrace = PublishTrace.start(atLimit, "bluesky", TEXT);
        atLimit.publicationRequest("bsky-200", endpoint, "POST", "{\"writes\":[" + String.join(",", writes.subList(0, 200)) + "]}");
        atLimit.response("bsky-200", 200);
        assertTrue(atLimit.awaitBody());
        waitForId(atLimitTrace, "rkey199");
        assertDoesNotThrow(() -> atLimitTrace.assertMatched("rkey199"));
        atLimitTrace.close();
    }

    @Test
    void createRecordExigeCollectionDePost() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"uri\":\"at://did:plc:abc/app.bsky.feed.post/3krecord222aaa\"}").put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "bluesky", TEXT);
        cdp.publicationRequest("like", "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.createRecord", "POST",
                "{\"collection\":\"app.bsky.feed.like\",\"record\":{\"text\":\"" + TEXT + "\"}}");
        cdp.response("like", 200);
        assertTrue(cdp.awaitBody());
        Thread.sleep(50);
        assertTrue(trace.ids().isEmpty());
        trace.close();
    }

    @Test
    void rejeitaHostEEndpointBlueskyForaDaLista() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = PublishTrace.start(cdp, "bluesky", TEXT);
        cdp.publicationRequest("bsky-evil", "https://evil-bsky.network/xrpc/com.atproto.repo.createRecord", "POST", TEXT);
        cdp.response("bsky-evil", 200);
        cdp.publicationRequest("bsky-get", "https://auriporia.us-west.host.bsky.network/xrpc/com.atproto.repo.getRecord", "POST", TEXT);
        cdp.response("bsky-get", 200);
        assertNadaCapturadoComEventosCompletos(cdp, trace);
        trace.close();
    }

    @Test
    void capturaSomenteIdDoStatusMastodonERejeitaOutrosEndpoints() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"id\":\"113000000000000001\",\"account\":{\"id\":\"999\"},\"media_attachments\":[{\"id\":\"777\"}]}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "mastodon", TEXT);
        cdp.publicationRequest("mastodon", "https://mastodon.social/api/v1/statuses", "POST", TEXT);
        cdp.response("mastodon", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "113000000000000001");
        assertDoesNotThrow(() -> trace.assertMatched("113000000000000001"));
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("999"));
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("777"));
        trace.close();

        FakeCdp favourite = new FakeCdp();
        PublishTrace favouriteTrace = PublishTrace.start(favourite, "mastodon", TEXT);
        favourite.publicationRequest("favourite", "https://mastodon.social/api/v1/statuses/1/favourite", "POST", TEXT);
        favourite.response("favourite", 200);
        assertNadaCapturadoComEventosCompletos(favourite, favouriteTrace);
        favouriteTrace.close();
    }

    @Test
    void capturaTweetXIncluindoVarianteDeVisibilidadeERejeitaOutrosDadosEEndpoints() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"data\":{\"create_tweet\":{\"tweet_results\":{\"result\":{\"rest_id\":\"1850000000000000001\",\"core\":{\"user_results\":{\"result\":{\"rest_id\":\"42\"}}}}}}}}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "x", TEXT);
        cdp.publicationRequest("x-create", "https://x.com/i/api/graphql/AbC_1-x/CreateTweet", "POST", TEXT);
        cdp.response("x-create", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "1850000000000000001");
        assertDoesNotThrow(() -> trace.assertMatched("1850000000000000001"));
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("42"));
        trace.close();

        FakeCdp visibility = new FakeCdp();
        visibility.response = Json.obj().put("body", "{\"data\":{\"create_tweet\":{\"tweet_results\":{\"result\":{\"__typename\":\"TweetWithVisibilityResults\",\"tweet\":{\"rest_id\":\"1850000000000000002\"}}}}}}")
                .put("base64Encoded", false);
        PublishTrace visibilityTrace = PublishTrace.start(visibility, "x", TEXT);
        visibility.publicationRequest("x-visibility", "https://x.com/i/api/graphql/AbC_1-x/CreateTweet", "POST", TEXT);
        visibility.response("x-visibility", 200);
        assertTrue(visibility.awaitBody());
        waitForId(visibilityTrace, "1850000000000000002");
        assertDoesNotThrow(() -> visibilityTrace.assertMatched("1850000000000000002"));
        visibilityTrace.close();

        FakeCdp delete = new FakeCdp();
        PublishTrace deleteTrace = PublishTrace.start(delete, "x", TEXT);
        delete.publicationRequest("x-delete", "https://x.com/i/api/graphql/AbC/DeleteTweet", "POST", TEXT);
        delete.response("x-delete", 200);
        assertNadaCapturadoComEventosCompletos(delete, deleteTrace);
        deleteTrace.close();
    }

    /** Regressao 11/12: o X publica tambem por api.x.com/graphql/<id>/CreateTweet (sem /i/api). */
    @Test
    void capturaTweetXPeloCaminhoGraphqlSemIApi() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"data\":{\"create_tweet\":{\"tweet_results\":{\"result\":{\"rest_id\":\"1850000000000000009\"}}}}}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "x", TEXT);
        cdp.publicationRequest("x-api", "https://api.x.com/graphql/1pSLhrrFuwTJxuURnf1mEA/CreateTweet", "POST", TEXT);
        cdp.response("x-api", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "1850000000000000009");
        assertDoesNotThrow(() -> trace.assertMatched("1850000000000000009"));
        trace.close();

        FakeCdp outro = new FakeCdp();
        PublishTrace outroTrace = PublishTrace.start(outro, "x", TEXT);
        outro.publicationRequest("x-outro", "https://api.x.com/outra/graphql/abc/CreateTweet", "POST", TEXT);
        outro.response("x-outro", 200);
        assertNadaCapturadoComEventosCompletos(outro, outroTrace);
        outroTrace.close();
    }

    @Test
    void capturaTweetXNosHostsTwitterERejeitaHostComPrefixo() throws Exception {
        String response = "{\"data\":{\"create_tweet\":{\"tweet_results\":{\"result\":{\"rest_id\":\"1850000000000000003\"}}}}}";
        for (String host : List.of("twitter.com", "mobile.twitter.com")) {
            FakeCdp cdp = new FakeCdp();
            cdp.response = Json.obj().put("body", response).put("base64Encoded", false);
            PublishTrace trace = PublishTrace.start(cdp, "x", TEXT);
            cdp.publicationRequest(host, "https://" + host + "/i/api/graphql/abc/CreateTweet", "POST", TEXT);
            cdp.response(host, 200);
            assertTrue(cdp.awaitBody());
            waitForId(trace, "1850000000000000003");
            assertDoesNotThrow(() -> trace.assertMatched("1850000000000000003"));
            trace.close();
        }

        FakeCdp evil = new FakeCdp();
        PublishTrace evilTrace = PublishTrace.start(evil, "x", TEXT);
        evil.publicationRequest("evil", "https://eviltwitter.com/i/api/graphql/abc/CreateTweet", "POST", TEXT);
        evil.response("evil", 200);
        assertNadaCapturadoComEventosCompletos(evil, evilTrace);
        evilTrace.close();
    }

    @Test
    void capturaIdDeCriacaoPinterest() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"resource_response\":{\"data\":{\"id\":\"1234567890123\"}}}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "pinterest", TEXT);
        String body = "source_url=%2Fpin-creation-tool%2F&data=" +
                java.net.URLEncoder.encode("{\"options\":{\"title\":\"" + TEXT + "\"}}", java.nio.charset.StandardCharsets.UTF_8);
        cdp.publicationRequest("pin-create", "https://br.pinterest.com/resource/PinResource/create/", "POST", body);
        cdp.response("pin-create", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "1234567890123");
        assertDoesNotThrow(() -> trace.assertMatched("1234567890123"));
        trace.close();
    }

    @Test
    void rejeitaRedeSemSuporte() {
        assertThrows(IllegalArgumentException.class, () -> PublishTrace.start(new FakeCdp(), "linkedin", TEXT));
    }

    @Test
    void capturaComentarioReddit() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body",
                "<shreddit-comment author=\"x\" thingid=\"t1_zz9yy8\" depth=\"0\">texto</shreddit-comment>")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        String body = "comment="
                + java.net.URLEncoder.encode(TEXT, java.nio.charset.StandardCharsets.UTF_8);
        cdp.publicationRequest("r", "https://www.reddit.com/svc/shreddit/t3_abc123/create-comment", "POST", body);
        cdp.response("r", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "zz9yy8");
        assertEquals(Set.of("zz9yy8"), trace.ids());
        trace.close();
    }

    @Test
    void capturaPostNovoRedditPeloGraphqlSoT3() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body",
                "{\"data\":{\"createPost\":{\"ok\":true,\"post\":{\"id\":\"t3_1y2abcd\"},\"sub\":\"t5_mbc2e\",\"c\":\"t1_naoconta\"}}}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequest("g", "https://www.reddit.com/svc/shreddit/graphql", "POST",
                Json.write(Json.obj().put("operation", "CreatePost").put("title", TEXT)));
        cdp.response("g", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "1y2abcd");
        assertEquals(Set.of("1y2abcd"), trace.ids());
        trace.close();
    }

    @Test
    void rotasDePostNovoDoReddit() {
        assertTrue(PublishTrace.redditPostPath("/svc/shreddit/graphql"));
        assertTrue(PublishTrace.redditPostPath("/api/submit"));
        assertTrue(PublishTrace.redditPostPath("/svc/shreddit/r/gtabrasil/submit"));
        assertFalse(PublishTrace.redditPostPath("/svc/shreddit/events"));
        assertFalse(PublishTrace.redditPostPath("/svc/shreddit/graphql/x"));
    }

    @Test
    void capturaComentarioRedditComAtributoComplexoEAspasEscapadas() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body",
                "<shreddit-comment data-x=\"a>b\" thingid=&quot;t1_19sjd4bep7zgk&quot;>x</shreddit-comment>"
                        + "<a href=\"/r/c/comments/1xt0g3k/x/19sjd4bep7zgk/\">t1_19sjd4bep7zgk</a>")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequest("r", "https://www.reddit.com/svc/shreddit/t3_1xt0g3k/create-comment", "POST",
                "comment=" + java.net.URLEncoder.encode(TEXT, java.nio.charset.StandardCharsets.UTF_8));
        cdp.response("r", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "19sjd4bep7zgk");
        assertEquals(Set.of("19sjd4bep7zgk"), trace.ids());
        trace.close();
    }

    @Test
    void rejeitaEndpointRedditForaDoCreateComment() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequest("e", "https://www.reddit.com/svc/shreddit/events", "POST", "comment=texto%20aprovado");
        cdp.response("e", 200);
        assertNadaCapturadoComEventosCompletos(cdp, trace);
        trace.close();
    }

    @Test
    void respostaRedditSemComentarioNaoInvalidaTrace() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "<html><body>ok</body></html>").put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequest("r", "https://www.reddit.com/svc/shreddit/t1_def456/create-comment", "POST",
                "comment=texto%20aprovado");
        cdp.response("r", 200);
        assertTrue(cdp.awaitBody());
        Thread.sleep(200);
        assertTrue(trace.ids().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("x"));
        trace.close();
    }

    @Test
    void capturaIdDeComentarioInstagram() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body",
                "{\"id\":\"18011122233\",\"text\":\"...\",\"from\":{\"pk\":\"555\",\"username\":\"u\"},\"status\":\"ok\"}")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "ig", TEXT);
        cdp.publicationRequest("c", "https://www.instagram.com/api/v1/web/comments/3123456789/add/",
                "POST", "comment_text=texto%20aprovado");
        cdp.response("c", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "18011122233");
        assertTrue(trace.ids().contains("18011122233"));
        trace.close();
    }

    @Test
    void chaveIdForaDoEndpointDeComentarioNaoCapturada() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.response = Json.obj().put("body", "{\"id\":\"999\"}").put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "ig", TEXT);
        cdp.publicationRequest("o", "https://www.instagram.com/api/v1/media/123/configure/",
                "POST", "caption=texto%20aprovado");
        cdp.response("o", 200);
        assertTrue(cdp.awaitBody());
        Thread.sleep(200);
        assertTrue(trace.ids().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("999"));
        trace.close();
    }

    @Test
    void redditSemPostDataBuscaCorpoViaGetRequestPostData() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.requestPostData = Json.obj().put("postData",
                "------boundary\r\nContent-Disposition: form-data; name=\"comment\"\r\n\r\n" + TEXT + "\r\n------boundary--");
        cdp.response = Json.obj().put("body",
                "<shreddit-comment author=\"x\" thingid=\"t1_abc123\" depth=\"0\">texto</shreddit-comment>")
                .put("base64Encoded", false);
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequestSemCorpo("r", "https://www.reddit.com/svc/shreddit/t3_abc123/create-comment");
        cdp.response("r", 200);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "abc123");
        assertEquals(Set.of("abc123"), trace.ids());
        trace.close();
    }

    @Test
    void redditSemPostDataSemTextoDescartaSemLerResposta() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.requestPostData = Json.obj().put("postData", "------boundary\r\noutro conteudo\r\n------boundary--");
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequestSemCorpo("r", "https://www.reddit.com/svc/shreddit/t3_abc123/create-comment");
        cdp.response("r", 200);
        Thread.sleep(300);
        assertFalse(cdp.bodyRequested.await(100, TimeUnit.MILLISECONDS),
                "Network.getResponseBody nao deveria ser chamado");
        assertTrue(trace.ids().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("abc123"));
        trace.close();
    }

    @Test
    void redditFalhaEmGetRequestPostDataMantemTraceValidoComErro() throws Exception {
        FakeCdp cdp = new FakeCdp();
        cdp.failPostData = true;
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequestSemCorpo("r", "https://www.reddit.com/svc/shreddit/t3_abc123/create-comment");
        cdp.response("r", 200);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        String diag = "";
        while (System.nanoTime() < deadline) {
            diag = trace.diagnostico();
            if (diag.contains("erro=") && !diag.contains("erro=-")) break;
            Thread.sleep(50);
        }
        assertTrue(trace.diagnostico().contains("erro="));
        assertFalse(trace.diagnostico().contains("erro=-"));
        assertTrue(trace.ids().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> trace.assertMatched("x"));
        trace.close();
    }

    @Test
    void redditDiagnosticoRegistraCaminhoComTextoMesmoRejeitado() {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = PublishTrace.start(cdp, "reddit", TEXT);
        cdp.publicationRequest("e", "https://www.reddit.com/svc/shreddit/events", "POST", "comment=texto%20aprovado");
        cdp.response("e", 200);
        String diag = trace.diagnostico();
        assertTrue(diag.contains("caminhosComTexto="));
        assertTrue(diag.contains("/svc/shreddit/events"));
        assertTrue(diag.contains("caminhoOk=0"));
        trace.close();
    }

    @Test
    void diagnosticoDoFluxoFelizExpoeIdEContador() throws Exception {
        FakeCdp cdp = new FakeCdp();
        PublishTrace trace = start(cdp);
        cdp.publicationRequest("c", "https://www.instagram.com/api/v1/media/123/configure/",
                "POST", "caption=texto%20aprovado");
        cdp.response("c", 201);
        assertTrue(cdp.awaitBody());
        waitForId(trace, "media_123");
        String diag = trace.diagnostico();
        assertTrue(diag.contains("ids="));
        assertTrue(diag.contains("media_123"));
        assertTrue(diag.contains("comTexto=1"));
        trace.close();
    }

    @TempDir
    Path tmp;

    @Test
    void responseProofAceitaRedeReddit() throws Exception {
        BatchStore bs = new BatchStore(TextGateTest.storeComGate(tmp, "exit 0", 30));
        String expect = "texto aprovado de teste 123";
        String captura = "{\"network\":\"reddit\",\"kind\":\"capture_ids\",\"selector\":\"css:article\",\"attr\":\"data-id\","
                + "\"name\":\"posts\",\"expect\":\"" + expect + "\",\"responseProof\":true}";
        String digitado = "{\"network\":\"reddit\",\"kind\":\"type\",\"selector\":\"css:textarea\",\"text\":\"" + expect + "\"}";
        String publica = "{\"network\":\"reddit\",\"kind\":\"click\",\"selector\":\"css:button\"}";
        String verifica = "{\"network\":\"reddit\",\"kind\":\"verify_new_id\",\"selector\":\"css:article\",\"attr\":\"data-id\","
                + "\"name\":\"posts\",\"expect\":\"" + expect + "\",\"responseProof\":true}";
        assertEquals("reddit",
                bs.validate(Json.parse("[" + captura + "," + digitado + "," + publica + "," + verifica + "]")));
    }
}
