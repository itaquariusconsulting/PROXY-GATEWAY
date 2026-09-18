package com.aquarius.proxy.controller;

import com.aquarius.proxy.config.PassthroughProperties;
import com.aquarius.proxy.exception.ProxyException;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.InputStreamEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;

/**
 * Passthrough transparente hacia un servicio interno.
 *
 * <p>Existe porque un cliente NATIVO (la app movil de RRHH) no puede hablar el
 * protocolo de envelope de {@code /forward}: necesita REST normal para que el
 * cliente generado desde el OpenAPI funcione, y bytes crudos en vez de base64
 * para las descargas y las subidas.</p>
 *
 * <pre>
 *   GET  /proxy-gateway/pass/rrhh/auth/me
 *        -> GET  http://127.0.0.1:11102/api/auth/me
 *
 *   POST /proxy-gateway/pass/rrhh/evaluaciones/mias/7/responder
 *        -> POST http://127.0.0.1:11102/api/evaluaciones/mias/7/responder
 * </pre>
 *
 * <p>Se conservan metodo, ruta, query string, headers y cuerpo, en ambos
 * sentidos, sin materializar el body en memoria (streaming puro). Sirve igual
 * para JSON, para subir un PDF y para descargar un ZIP.</p>
 *
 * <h3>Sobre la seguridad</h3>
 * <p>Este endpoint NO exige el {@code X-Proxy-Token} del gateway, y es una
 * decision deliberada: un secreto incrustado en un APK deja de ser un secreto
 * en cuanto alguien descomprime el archivo. La autenticacion real la hace el
 * backend destino con su JWT, que es donde debe estar.</p>
 *
 * <p>A cambio, el cliente NO elige el destino: solo puede pedir un alias que ya
 * este configurado en el servidor. Eso hace este endpoint estructuralmente mas
 * seguro que {@code /forward}, donde la URL destino viaja en la peticion.</p>
 */
@RestController
public class PassthroughController {

    private static final Logger log = LoggerFactory.getLogger(PassthroughController.class);

    /** Headers del cliente que no se reenvian (son del transporte, no del mensaje). */
    private static final Set<String> SKIP_REQUEST_HEADERS = Set.of(
            "host", "connection", "keep-alive", "content-length",
            "transfer-encoding", "x-proxy-token", "expect", "upgrade"
    );

    /** Headers de la respuesta que no se propagan al cliente. */
    private static final Set<String> SKIP_RESPONSE_HEADERS = Set.of(
            "connection", "keep-alive", "transfer-encoding", "trailer",
            "upgrade", "proxy-authenticate", "proxy-authorization", "te",
            "content-length"
    );

    private static final Set<String> METHODS_WITH_BODY = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final CloseableHttpClient httpClient;
    private final PassthroughProperties props;

    public PassthroughController(CloseableHttpClient httpClient, PassthroughProperties props) {
        this.httpClient = httpClient;
        this.props = props;
    }

    @RequestMapping(
            value = "/pass/{alias}/**",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
                      RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.HEAD,
                      RequestMethod.OPTIONS})
    public void pass(@PathVariable("alias") String alias,
                     HttpServletRequest http,
                     HttpServletResponse out) {

        String base = props.baseDe(alias);
        if (base == null) {
            throw new ProxyException(HttpStatus.NOT_FOUND,
                    "Alias de passthrough no configurado: " + alias);
        }

        URI target = construirDestino(base, alias, http);
        String metodo = http.getMethod().toUpperCase(Locale.ROOT);
        HttpRequestBase req = nuevaPeticion(metodo, target);

        copiarHeadersDeEntrada(http, req);
        adjuntarCuerpo(http, req, metodo);

        long t0 = System.currentTimeMillis();
        try (CloseableHttpResponse resp = httpClient.execute(req)) {
            int status = resp.getStatusLine().getStatusCode();
            out.setStatus(status);

            for (Header h : resp.getAllHeaders()) {
                if (SKIP_RESPONSE_HEADERS.contains(h.getName().toLowerCase(Locale.ROOT))) continue;
                out.addHeader(h.getName(), h.getValue());
            }

            HttpEntity entity = resp.getEntity();
            if (entity == null) {
                out.flushBuffer();
            } else {
                try (InputStream in = entity.getContent();
                     OutputStream os = out.getOutputStream()) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        os.write(buf, 0, n);
                    }
                    os.flush();
                }
            }
            log.debug("[passthrough] {} {} -> {} en {} ms",
                    metodo, target, status, System.currentTimeMillis() - t0);

        } catch (IOException ex) {
            log.error("[passthrough] fallo conexion a {}: {}", target, ex.getMessage());
            throw new ProxyException(HttpStatus.BAD_GATEWAY,
                    "No se pudo contactar el servicio destino: " + ex.getMessage(), ex);
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Arma la URL destino conservando EXACTAMENTE lo que escribio el cliente.
     *
     * <p>Se trabaja sobre {@code getRequestURI()} y {@code getQueryString()},
     * que vienen ya codificados, y se concatenan tal cual. Usar un URIBuilder
     * aqui seria un error: decodificaria y volveria a codificar, y un DNI con
     * espacio o un filtro con tilde llegarian distintos al backend.</p>
     */
    private URI construirDestino(String base, String alias, HttpServletRequest http) {
        String uri = http.getRequestURI();                 // /proxy-gateway/pass/rrhh/auth/me
        String ctx = http.getContextPath();                // /proxy-gateway
        String resto = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                ? uri.substring(ctx.length())
                : uri;                                     // /pass/rrhh/auth/me
        String prefijo = "/pass/" + alias;
        String ruta = resto.length() > prefijo.length()
                ? resto.substring(prefijo.length())
                : "";                                      // /auth/me

        // Defensa contra "/pass/rrhh/../../otra-cosa": el destino debe seguir
        // colgando de la base configurada.
        if (ruta.contains("..")) {
            throw new ProxyException(HttpStatus.BAD_REQUEST, "Ruta no permitida.");
        }
        if (!ruta.isEmpty() && !ruta.startsWith("/")) {
            ruta = "/" + ruta;
        }

        StringBuilder sb = new StringBuilder(base).append(ruta);
        String qs = http.getQueryString();
        if (qs != null && !qs.isEmpty()) {
            sb.append('?').append(qs);
        }
        try {
            return URI.create(sb.toString());
        } catch (IllegalArgumentException ex) {
            throw new ProxyException(HttpStatus.BAD_REQUEST, "URL destino invalida: " + ex.getMessage(), ex);
        }
    }

    /** Crea la peticion Apache para un metodo arbitrario, con o sin cuerpo. */
    private HttpRequestBase nuevaPeticion(String metodo, URI uri) {
        HttpRequestBase req;
        if (METHODS_WITH_BODY.contains(metodo)) {
            req = new HttpEntityEnclosingRequestBase() {
                @Override public String getMethod() { return metodo; }
            };
        } else {
            req = new HttpRequestBase() {
                @Override public String getMethod() { return metodo; }
            };
        }
        req.setURI(uri);
        return req;
    }

    /**
     * Copia los headers del cliente e inyecta su IP real, para que la auditoria
     * del backend no registre 127.0.0.1 (que es la IP del propio gateway).
     */
    private void copiarHeadersDeEntrada(HttpServletRequest http, HttpRequestBase req) {
        Enumeration<String> nombres = http.getHeaderNames();
        while (nombres != null && nombres.hasMoreElements()) {
            String n = nombres.nextElement();
            if (n == null) continue;
            if (SKIP_REQUEST_HEADERS.contains(n.toLowerCase(Locale.ROOT))) continue;
            req.setHeader(n, http.getHeader(n));
        }
        String peer = http.getRemoteAddr();
        if (peer != null && !peer.isBlank()) {
            String previo = http.getHeader("X-Forwarded-For");
            boolean hayPrevio = previo != null && !previo.isBlank();
            req.setHeader("X-Forwarded-For", hayPrevio ? previo + ", " + peer : peer);
            req.setHeader("X-Real-IP", hayPrevio ? previo.split(",")[0].trim() : peer);
        }
    }

    /**
     * Engancha el cuerpo de la peticion como stream, sin leerlo a memoria: una
     * subida de 100 MB pasa igual que una de 1 KB.
     */
    private void adjuntarCuerpo(HttpServletRequest http, HttpRequestBase req, String metodo) {
        if (!METHODS_WITH_BODY.contains(metodo)) return;
        if (!(req instanceof HttpEntityEnclosingRequestBase)) return;
        try {
            long largo = http.getContentLengthLong();
            InputStreamEntity entidad = new InputStreamEntity(http.getInputStream(), largo);
            String ct = http.getContentType();
            if (ct != null && !ct.isBlank()) {
                req.setHeader("Content-Type", ct);
            }
            ((HttpEntityEnclosingRequestBase) req).setEntity(entidad);
        } catch (IOException ex) {
            throw new ProxyException(HttpStatus.BAD_REQUEST,
                    "No se pudo leer el cuerpo de la peticion: " + ex.getMessage(), ex);
        }
    }
}
