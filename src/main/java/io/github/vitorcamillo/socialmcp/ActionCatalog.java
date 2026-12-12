package io.github.vitorcamillo.socialmcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Catalogo das acoes de cada rede, lido de SOCIAL_MCP_HOME/recipes/&lt;rede&gt;.json.
 * Classe pura: so le os arquivos informados, sem navegador e sem escrita em disco.
 * Serve para a IA descobrir as acoes por tool em vez de abrir a receita.
 */
final class ActionCatalog {
    /** Nome de rede aceito como arquivo direto em recipesDir. */
    private static final Pattern REDE = Pattern.compile("^[a-z0-9_-]{1,40}$");
    private static final int LIMITE_DESCRICAO = 160;
    private static final int LIMITE_STATUS = 160;
    private static final int LIMITE_MOTIVO = 200;
    private static final String COMO_USAR =
            "social_action {network, action, params}. leitura roda na hora; escrita vira rascunho de lote.";

    private ActionCatalog() {}

    /**
     * @param recipesDir pasta com &lt;rede&gt;.json
     * @param provasFile provas.json (pode ser null ou nao existir)
     * @param networks   redes a listar, na ordem recebida
     * @param filtro     null/vazio = todas; senao so acoes cujo nome contem o trecho (minusculas)
     */
    static ObjectNode montar(Path recipesDir, Path provasFile, List<String> networks, String filtro) {
        ObjectNode out = Json.obj();
        ObjectNode redes = out.putObject("redes");
        String busca = filtro == null ? "" : filtro.toLowerCase(Locale.ROOT);
        if (networks != null) {
            for (String rede : networks) {
                if (rede == null) continue; // sem nome nao ha chave possivel no JSON
                redes.set(rede, montarRede(recipesDir, provasFile, rede, busca));
            }
        }
        out.put("comoUsar", COMO_USAR);
        return out;
    }

    /** Catalogo de uma rede; erro curto no lugar das listas quando nao da para ler. */
    private static ObjectNode montarRede(Path recipesDir, Path provasFile, String rede, String busca) {
        ObjectNode r = Json.obj();
        if (!REDE.matcher(rede).matches()) return r.put("erro", "rede invalida");
        Path arquivo = recipesDir == null ? null : recipesDir.resolve(rede + ".json");
        if (arquivo == null || !Files.isRegularFile(arquivo, LinkOption.NOFOLLOW_LINKS)) {
            return r.put("erro", "sem arquivo");
        }
        JsonNode def;
        try {
            def = Json.parse(Files.readString(arquivo, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return r.put("erro", "falha ao ler");
        } catch (RuntimeException e) {
            return r.put("erro", "json invalido");
        }
        if (def == null) return r.put("erro", "json invalido"); // conteudo vazio em versoes em que readTree devolve null
        JsonNode acoes = def.path("actions");
        if (!acoes.isObject()) return r.put("erro", "sem actions");

        List<ObjectNode> leitura = new ArrayList<>();
        List<ObjectNode> escrita = new ArrayList<>();
        List<ObjectNode> naoSuportadas = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = acoes.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String acao = e.getKey();
            JsonNode d = e.getValue();
            if (!d.isObject()) continue;
            if (!busca.isEmpty() && !acao.toLowerCase(Locale.ROOT).contains(busca)) continue;
            String motivo = texto(d.get("naoSuportado"));
            if (!motivo.isBlank()) {
                naoSuportadas.add(Json.obj().put("acao", acao).put("motivo", cortar(motivo, LIMITE_MOTIVO)));
                continue;
            }
            ObjectNode item = Json.obj().put("acao", acao);
            ArrayNode params = item.putArray("params");
            for (JsonNode p : d.path("params")) params.add(p.asText());
            item.put("descricao", cortar(descricao(d), LIMITE_DESCRICAO));
            if (d.path("readOnly").asBoolean(false)) {
                leitura.add(item);
            } else {
                item.put("provada", Recipes.receitaProvada(d, rede, acao, provasFile));
                String status = texto(d.get("status"));
                if (!status.isEmpty()) item.put("status", cortar(status, LIMITE_STATUS));
                JsonNode ajuda = d.get("paramHelp");
                if (ajuda != null && ajuda.isObject()) item.set("ajuda", ajuda.deepCopy());
                escrita.add(item);
            }
        }
        r.set("leitura", lista(leitura));
        r.set("escrita", lista(escrita));
        r.set("naoSuportadas", lista(naoSuportadas));
        return r;
    }

    /** Ordena pelo nome da acao e copia para um array JSON. */
    private static ArrayNode lista(List<ObjectNode> itens) {
        itens.sort(Comparator.comparing(n -> n.path("acao").asText()));
        ArrayNode a = Json.M.createArrayNode();
        for (ObjectNode i : itens) a.add(i);
        return a;
    }

    /** Texto da acao; description ausente cai para a do primeiro passo e, sem nada, vira "". */
    private static String descricao(JsonNode acao) {
        String d = texto(acao.get("description"));
        if (!d.isEmpty()) return d;
        JsonNode steps = acao.get("steps");
        if (steps != null && steps.isArray() && !steps.isEmpty()) {
            JsonNode primeiro = steps.get(0);
            if (primeiro != null && primeiro.isObject()) return texto(primeiro.get("description"));
        }
        return "";
    }

    private static String texto(JsonNode n) {
        return n == null || n.isNull() ? "" : n.asText("");
    }

    private static String cortar(String s, int limite) {
        return s.length() > limite ? s.substring(0, limite) : s;
    }
}
