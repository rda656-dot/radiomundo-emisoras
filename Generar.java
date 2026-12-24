import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

/**
 * Descarga las emisoras de Radio Browser y escribe salida/emisoras.json.gz con los campos que usa
 * la aplicación, los mismos nombres que en Radio Browser. Uso: java Generar.java
 */
public final class Generar {

    private static final String[] SERVIDORES = {
            "https://all.api.radio-browser.info",
            "https://de1.api.radio-browser.info",
            "https://fi1.api.radio-browser.info",
    };
    private static final int PAGINA = 10_000;
    /** Con menos emisoras se supone que algo ha ido mal y no se publica nada. */
    private static final int MINIMO = 40_000;
    /** A cuántas emisoras populares sin logo se les busca uno en su web. */
    private static final int BUSCAR_LOGO = 3_000;
    private static final String AGENTE = "RadioMundo/1.0";

    private static final HttpClient RED = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10)).build();

    public static void main(String[] args) throws Exception {
        Map<String, Map<String, Object>> emisoras = new LinkedHashMap<>();
        for (int desde = 0; ; desde += PAGINA) {
            List<?> pagina = (List<?>) new Json(descargar(desde)).leer();
            if (pagina.isEmpty()) break;
            for (Object o : pagina) anadir(emisoras, (Map<?, ?>) o);
            System.out.println(emisoras.size() + " emisoras");
        }
        if (emisoras.size() < MINIMO) {
            throw new IOException("Solo hay " + emisoras.size() + " emisoras: no se publica");
        }
        List<Map<String, Object>> lista = new ArrayList<>(emisoras.values());
        lista.sort(Comparator.comparingLong(e -> -(Long) e.get("clickcount")));
        int encontrados = buscarLogos(lista);

        long conLogo = lista.stream().filter(e -> !texto(e.get("favicon")).isEmpty()).count();
        Files.createDirectories(Path.of("salida"));
        try (OutputStream s = new GZIPOutputStream(
                Files.newOutputStream(Path.of("salida", "emisoras.json.gz")), 1 << 16)) {
            s.write('[');
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < lista.size(); i++) {
                b.setLength(0);
                if (i > 0) b.append(",\n");
                escribir(b, lista.get(i));
                b.append('}');
                s.write(b.toString().getBytes(StandardCharsets.UTF_8));
            }
            s.write(']');
        }
        String estado = "{\n  \"fecha\": \"" + LocalDate.now() + "\",\n  \"emisoras\": " + lista.size()
                + ",\n  \"con_logo\": " + conLogo + ",\n  \"logos_encontrados\": " + encontrados + "\n}\n";
        Files.writeString(Path.of("estado.json"), estado);
        System.out.println(estado);
        System.exit(0); // no espera a las conexiones que sigan abiertas
    }

    private static String descargar(int desde) throws Exception {
        Exception ultimo = null;
        for (int intento = 0; intento < SERVIDORES.length * 2; intento++) {
            try {
                HttpResponse<String> r = RED.send(peticion(SERVIDORES[intento % SERVIDORES.length]
                        + "/json/stations/search?hidebroken=true&order=name&limit=" + PAGINA
                        + "&offset=" + desde, 120), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) return r.body();
                ultimo = new IOException("Respuesta " + r.statusCode());
            } catch (IOException e) {
                ultimo = e;
            }
            Thread.sleep(2_000);
        }
        throw ultimo;
    }

    private static HttpRequest peticion(String url, int segundos) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(segundos))
                .header("User-Agent", AGENTE).build();
    }

    private static void anadir(Map<String, Map<String, Object>> emisoras, Map<?, ?> o) {
        String id = texto(o.get("stationuuid"));
        String nombre = texto(o.get("name"));
        String url = texto(o.get("url_resolved"));
        if (url.isEmpty()) url = texto(o.get("url"));
        if (id.isEmpty() || nombre.isEmpty() || !esWeb(url)) return;
        String logo = texto(o.get("favicon"));
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("stationuuid", id);
        e.put("name", nombre);
        e.put("url_resolved", url);
        e.put("countrycode", texto(o.get("countrycode")).toUpperCase(Locale.ROOT));
        e.put("tags", texto(o.get("tags")));
        e.put("bitrate", numero(o.get("bitrate")));
        e.put("clickcount", numero(o.get("clickcount")));
        e.put("favicon", logoValido(logo) ? logo : "");
        e.put("homepage", texto(o.get("homepage"))); // solo para buscar el logo; no se publica
        emisoras.put(id, e);
    }

    private static String texto(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static long numero(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static boolean esWeb(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.startsWith("http://") || u.startsWith("https://");
    }

    /** Android no sabe dibujar SVG. */
    private static boolean logoValido(String url) {
        return esWeb(url) && url.length() < 1_000 && !url.toLowerCase(Locale.ROOT).contains(".svg");
    }

    // ---------- Logos ----------

    private static int buscarLogos(List<Map<String, Object>> lista) throws InterruptedException {
        AtomicInteger encontrados = new AtomicInteger();
        ExecutorService hilos = Executors.newFixedThreadPool(48, tarea -> {
            Thread hilo = new Thread(tarea);
            hilo.setDaemon(true);
            return hilo;
        });
        lista.stream().filter(e -> texto(e.get("favicon")).isEmpty() && esWeb(texto(e.get("homepage"))))
                .limit(BUSCAR_LOGO).forEach(e -> hilos.execute(() -> {
                    String logo = logoDeLaWeb(texto(e.get("homepage")));
                    if (logo.isEmpty()) return;
                    e.put("favicon", logo);
                    encontrados.incrementAndGet();
                }));
        hilos.shutdown();
        if (!hilos.awaitTermination(6, TimeUnit.MINUTES)) {
            hilos.shutdownNow();
            hilos.awaitTermination(20, TimeUnit.SECONDS);
        }
        return encontrados.get();
    }

    private static final Pattern ENLACE = Pattern.compile("<link\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern REL = atributo("rel");
    private static final Pattern HREF = atributo("href");
    private static final Pattern IMAGEN = Pattern.compile("image/(png|jpe?g|webp|gif|x-icon|vnd.microsoft.icon).*");

    private static Pattern atributo(String nombre) {
        return Pattern.compile("\\b" + nombre + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))",
                Pattern.CASE_INSENSITIVE);
    }

    private static String valor(Pattern p, String etiqueta) {
        Matcher m = p.matcher(etiqueta);
        if (!m.find()) return "";
        return m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
    }

    /** El icono grande que la web ofrece a los móviles o, si no lo hay, el de la pestaña. */
    private static String logoDeLaWeb(String web) {
        try {
            Pagina pagina = abrir(web, 300_000);
            if (pagina == null || pagina.tipo.startsWith("audio/")) return "";
            String html = new String(pagina.contenido, StandardCharsets.UTF_8);
            String grande = "", pequeno = "";
            Matcher m = ENLACE.matcher(html);
            while (m.find()) {
                String rel = valor(REL, m.group()).toLowerCase(Locale.ROOT);
                String href = valor(HREF, m.group()).replace("&amp;", "&").trim();
                if (href.isEmpty() || !rel.contains("icon") || rel.contains("mask")) continue;
                String url = pagina.direccion.resolve(href).toString();
                if (!logoValido(url)) continue;
                if (rel.contains("apple-touch-icon")) grande = url;
                else pequeno = url;
            }
            for (String url : new String[]{grande, pequeno}) {
                if (!url.isEmpty() && esImagen(url)) return url;
            }
        } catch (IOException | RuntimeException e) {
            // La web no responde: la emisora se queda sin logo.
        }
        return "";
    }

    private static boolean esImagen(String url) throws IOException {
        Pagina pagina = abrir(url, 0);
        return pagina != null && IMAGEN.matcher(pagina.tipo).matches();
    }

    private record Pagina(URI direccion, String tipo, byte[] contenido) {
    }

    /**
     * Lee como mucho {@code maximo} bytes y durante unos segundos: hay webs que nunca terminan de
     * responder. Devuelve null si la respuesta no es correcta.
     */
    private static Pagina abrir(String direccion, int maximo) throws IOException {
        URI uri = URI.create(direccion);
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        for (int salto = 0; salto < 5; salto++) {
            if (!esWeb(uri.toString())) return null;
            HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection();
            try {
                c.setConnectTimeout(4_000);
                c.setReadTimeout(4_000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", AGENTE);
                int codigo = c.getResponseCode();
                String destino = c.getHeaderField("Location");
                if (codigo >= 300 && codigo < 400 && destino != null) {
                    uri = uri.resolve(destino);
                    continue;
                }
                if (codigo != 200) return null;
                String tipo = texto(c.getContentType()).toLowerCase(Locale.ROOT);
                ByteArrayOutputStream leido = new ByteArrayOutputStream();
                if (maximo > 0 && !tipo.startsWith("audio/")) {
                    byte[] trozo = new byte[8_192];
                    int n;
                    InputStream s = c.getInputStream();
                    while (leido.size() < maximo && System.nanoTime() < limite
                            && (n = s.read(trozo)) > 0) {
                        leido.write(trozo, 0, n);
                    }
                }
                return new Pagina(uri, tipo, leido.toByteArray());
            } finally {
                c.disconnect();
            }
        }
        return null;
    }

    // ---------- JSON ----------

    private static void escribir(StringBuilder b, Map<String, Object> e) {
        b.append('{');
        boolean primero = true;
        for (Map.Entry<String, Object> campo : e.entrySet()) {
            if (campo.getKey().equals("homepage")) continue;
            if (!primero) b.append(',');
            primero = false;
            b.append('"').append(campo.getKey()).append("\":");
            if (campo.getValue() instanceof Number) {
                b.append(campo.getValue());
                continue;
            }
            b.append('"');
            for (char c : campo.getValue().toString().toCharArray()) {
                if (c == '"' || c == '\\') b.append('\\').append(c);
                else if (c < 0x20 || Character.isSurrogate(c)) b.append(String.format("\\u%04x", (int) c));
                else b.append(c);
            }
            b.append('"');
        }
    }

    /** Lector mínimo de JSON, para no depender de librerías. */
    private static final class Json {
        private final String t;
        private int i;

        Json(String texto) {
            t = texto;
        }

        Object leer() throws IOException {
            char c = siguiente();
            if (c == '[') {
                i++;
                List<Object> lista = new ArrayList<>();
                if (siguiente() == ']') {
                    i++;
                    return lista;
                }
                do lista.add(leer()); while (separador(']'));
                return lista;
            }
            if (c == '{') {
                i++;
                Map<String, Object> mapa = new LinkedHashMap<>();
                if (siguiente() == '}') {
                    i++;
                    return mapa;
                }
                do {
                    siguiente();
                    String clave = cadena();
                    if (siguiente() != ':') throw error();
                    i++;
                    mapa.put(clave, leer());
                } while (separador('}'));
                return mapa;
            }
            if (c == '"') return cadena();
            int inicio = i;
            while (i < t.length() && ",]} \r\n\t".indexOf(t.charAt(i)) < 0) i++;
            String s = t.substring(inicio, i);
            switch (s) {
                case "null": return null;
                case "true": return true;
                case "false": return false;
                default:
                    try {
                        return Double.valueOf(s);
                    } catch (NumberFormatException e) {
                        throw error();
                    }
            }
        }

        /** Salta espacios y devuelve el carácter que viene, sin consumirlo. */
        private char siguiente() throws IOException {
            while (i < t.length() && t.charAt(i) <= ' ') i++;
            if (i >= t.length()) throw error();
            return t.charAt(i);
        }

        private boolean separador(char fin) throws IOException {
            char c = siguiente();
            i++;
            if (c == ',') return true;
            if (c == fin) return false;
            throw error();
        }

        private String cadena() throws IOException {
            if (t.charAt(i++) != '"') throw error();
            StringBuilder b = new StringBuilder();
            while (i < t.length()) {
                char c = t.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                c = t.charAt(i++);
                switch (c) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u':
                        b.append((char) Integer.parseInt(t.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default: b.append(c);
                }
            }
            throw error();
        }

        private IOException error() {
            return new IOException("JSON no válido en la posición " + i);
        }
    }
}
