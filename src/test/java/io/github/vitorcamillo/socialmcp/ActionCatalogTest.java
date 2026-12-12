package io.github.vitorcamillo.socialmcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Catalogo de acoes: so le as receitas, sem navegador e sem gravar nada. */
class ActionCatalogTest {

    @TempDir
    Path tmp;

    private Path recipes(String rede, String json) throws IOException {
        Path dir = tmp.resolve("recipes");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(rede + ".json"), json, StandardCharsets.UTF_8);
        return dir;
    }

    private static JsonNode rede(ObjectNode out, String nome) {
        return out.path("redes").path(nome);
    }

    private static List<String> acoes(JsonNode lista) {
        List<String> nomes = new ArrayList<>();
        for (JsonNode a : lista) nomes.add(a.path("acao").asText());
        return nomes;
    }

    private static List<String> nomes(JsonNode lista) {
        List<String> textos = new ArrayList<>();
        for (JsonNode n : lista) textos.add(n.asText());
        return textos;
    }

    @Test
    void separaLeituraEscritaENaoSuportadasEmOrdemAlfabetica() throws Exception {
        Path dir = recipes("mastodon", """
                {"network":"mastodon","_comentario":"ignorar","actions":{
                  "list_posts":{"readOnly":true,"description":"lista"},
                  "get_profile":{"readOnly":true,"description":"perfil"},
                  "reply":{"params":["postId","text"]},
                  "create_post":{"params":["text"]},
                  "unlike":{"naoSuportado":"sem botao"},
                  "invalida":"texto"
                }}
                """);
        ObjectNode out = ActionCatalog.montar(dir, null, List.of("mastodon"), null);
        JsonNode r = rede(out, "mastodon");
        assertEquals(List.of("get_profile", "list_posts"), acoes(r.path("leitura")));
        assertEquals(List.of("create_post", "reply"), acoes(r.path("escrita")));
        assertEquals(List.of("unlike"), acoes(r.path("naoSuportadas")));
        assertEquals("sem botao", r.path("naoSuportadas").get(0).path("motivo").asText());
        // params na ordem do arquivo; lista vazia quando ausente
        assertEquals(List.of("postId", "text"), nomes(r.path("escrita").get(1).path("params")));
        assertTrue(r.path("leitura").get(0).path("params").isArray());
        assertEquals(0, r.path("leitura").get(0).path("params").size());
        // naoSuportada nao aparece em leitura nem em escrita
        assertFalse(acoes(r.path("leitura")).contains("unlike"));
        assertFalse(acoes(r.path("escrita")).contains("unlike"));
        assertTrue(out.path("comoUsar").asText().startsWith("social_action {network, action, params}."));
        assertEquals("mastodon", out.path("redes").fieldNames().next());
    }

    @Test
    void provadaPorStatusPorProvasJsonESemProva() throws Exception {
        Path dir = recipes("ig", """
                {"network":"ig","actions":{
                  "create_post":{"params":["text"],"status":"provada 12/11/2026 (lote b1)"},
                  "edit_profile":{"params":["bio"]},
                  "reply":{"params":["text"]}
                }}
                """);
        Path provas = dir.getParent().resolve("provas.json");
        Files.writeString(provas, "{\"ig\":{\"edit_profile\":\"b7\"}}", StandardCharsets.UTF_8);

        JsonNode escrita = rede(ActionCatalog.montar(dir, provas, List.of("ig"), null), "ig").path("escrita");
        assertEquals(List.of("create_post", "edit_profile", "reply"), acoes(escrita));
        assertTrue(escrita.get(0).path("provada").asBoolean()); // status comeca com provada
        assertTrue(escrita.get(1).path("provada").asBoolean()); // entrada em provas.json
        assertFalse(escrita.get(2).path("provada").asBoolean()); // nenhuma das duas
        assertEquals("provada 12/11/2026 (lote b1)", escrita.get(0).path("status").asText());
        assertFalse(escrita.get(1).has("status"));
        assertFalse(escrita.get(2).has("status"));
        // sem provas.json e sem status, ninguem fica provada
        JsonNode semProvas = rede(ActionCatalog.montar(dir, null, List.of("ig"), null), "ig").path("escrita");
        assertFalse(semProvas.get(1).path("provada").asBoolean());
    }

    @Test
    void redeSemArquivoOuJsonQuebradoViraErroSemExcecaoEAsOutrasSeguem() throws Exception {
        Path dir = recipes("ok", """
                {"network":"ok","actions":{"list_posts":{"readOnly":true}}}
                """);
        Files.writeString(dir.resolve("quebrada.json"), "{nao json", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("semactions.json"), "{\"network\":\"semactions\"}", StandardCharsets.UTF_8);

        // chamada direta: qualquer excecao reprova o teste (a regra e nao lancar por causa de uma rede)
        ObjectNode out = ActionCatalog.montar(dir, null,
                List.of("ok", "ausente", "quebrada", "semactions"), null);
        assertEquals(List.of("list_posts"), acoes(rede(out, "ok").path("leitura")));
        for (String nome : List.of("ausente", "quebrada", "semactions")) {
            assertTrue(rede(out, nome).has("erro"), nome);
            assertTrue(rede(out, nome).path("erro").isTextual(), nome);
            assertFalse(rede(out, nome).has("leitura"), nome);
            assertFalse(rede(out, nome).has("escrita"), nome);
            assertFalse(rede(out, nome).has("naoSuportadas"), nome);
        }
    }

    @Test
    void filtroCasaTrechoDoNomeEmMinusculasNasTresListas() throws Exception {
        Path dir = recipes("x", """
                {"network":"x","actions":{
                  "get_profile":{"readOnly":true},
                  "edit_profile_bio":{"params":["bio"]},
                  "create_post":{"params":["text"]},
                  "edit_profile_old":{"naoSuportado":"antigo"}
                }}
                """);
        JsonNode r = rede(ActionCatalog.montar(dir, null, List.of("x"), "PROFILE"), "x");
        assertEquals(List.of("get_profile"), acoes(r.path("leitura")));
        assertEquals(List.of("edit_profile_bio"), acoes(r.path("escrita")));
        assertEquals(List.of("edit_profile_old"), acoes(r.path("naoSuportadas")));
        assertFalse(acoes(r.path("escrita")).contains("create_post"));
        // sem casamento as tres listas ficam vazias
        JsonNode vazio = rede(ActionCatalog.montar(dir, null, List.of("x"), "inexistente"), "x");
        assertEquals(0, vazio.path("leitura").size());
        assertEquals(0, vazio.path("escrita").size());
        assertEquals(0, vazio.path("naoSuportadas").size());
    }

    @Test
    void nomeDeRedeInvalidoViraErroSemTocarNoDisco() {
        // pasta nem criada: se tentasse ler o arquivo o erro seria "sem arquivo"
        Path dir = tmp.resolve("recipes");
        ObjectNode out = ActionCatalog.montar(dir, null,
                List.of("../x", "Rede", "", "nome.com.ponto"), null);
        for (String nome : List.of("../x", "Rede", "", "nome.com.ponto")) {
            assertEquals("rede invalida", rede(out, nome).path("erro").asText(), nome);
        }
        assertFalse(Files.exists(dir));
    }

    @Test
    void descricaoCaiParaPrimeiroPassoECortaEm160() throws Exception {
        String longa = "d".repeat(200);
        Path dir = recipes("y", """
                {"network":"y","actions":{
                  "get_profile":{"readOnly":true,"description":"%s"},
                  "list_posts":{"readOnly":true,"steps":[
                    {"kind":"goto","description":"descricao do primeiro passo"},
                    {"kind":"wait","description":"do segundo"}]},
                  "sem_descricao":{"readOnly":true,"steps":[{"kind":"goto"}]}
                }}
                """.formatted(longa));
        JsonNode leitura = rede(ActionCatalog.montar(dir, null, List.of("y"), null), "y").path("leitura");
        assertEquals(List.of("get_profile", "list_posts", "sem_descricao"), acoes(leitura));
        assertEquals(longa.substring(0, 160), leitura.get(0).path("descricao").asText());
        assertEquals(160, leitura.get(0).path("descricao").asText().length());
        assertEquals("descricao do primeiro passo", leitura.get(1).path("descricao").asText());
        assertEquals("", leitura.get(2).path("descricao").asText());
    }

    @Test
    void ajudaSoQuandoParamHelpEObjeto() throws Exception {
        Path dir = recipes("z", """
                {"network":"z","actions":{
                  "follow":{"params":["profile"],"paramHelp":"texto solto"},
                  "like":{"params":["postId"]},
                  "list_posts":{"readOnly":true,"paramHelp":{"tag":"assunto"}},
                  "reply":{"params":["postId"],"paramHelp":{"postId":"id do post"}}
                }}
                """);
        JsonNode r = rede(ActionCatalog.montar(dir, null, List.of("z"), null), "z");
        JsonNode escrita = r.path("escrita");
        assertEquals(List.of("follow", "like", "reply"), acoes(escrita));
        assertFalse(escrita.get(0).has("ajuda")); // paramHelp nao e objeto
        assertFalse(escrita.get(1).has("ajuda")); // sem paramHelp
        assertTrue(escrita.get(2).path("ajuda").isObject());
        assertEquals("id do post", escrita.get(2).path("ajuda").path("postId").asText());
        // leitura nunca leva ajuda, mesmo com paramHelp na receita
        assertEquals(List.of("list_posts"), acoes(r.path("leitura")));
        assertFalse(r.path("leitura").get(0).has("ajuda"));
    }

    @Test
    void motivoEStatusCortadosNosLimites() throws Exception {
        String motivo = "m".repeat(250);
        String status = "s".repeat(250);
        Path dir = recipes("w", """
                {"network":"w","actions":{
                  "unlike":{"naoSuportado":"%s"},
                  "reply":{"params":[],"status":"%s"}
                }}
                """.formatted(motivo, status));
        JsonNode r = rede(ActionCatalog.montar(dir, null, List.of("w"), null), "w");
        assertEquals(200, r.path("naoSuportadas").get(0).path("motivo").asText().length());
        assertEquals(160, r.path("escrita").get(0).path("status").asText().length());
    }
}
