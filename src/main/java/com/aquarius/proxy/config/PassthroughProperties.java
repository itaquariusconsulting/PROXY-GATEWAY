package com.aquarius.proxy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Destinos del passthrough transparente.
 *
 * <p>A diferencia de {@code /forward}, donde el CLIENTE indica la URL destino
 * dentro del envelope, aquui el destino lo fija el servidor: el cliente solo
 * elige un alias ya configurado. Eso elimina de raiz el riesgo de SSRF y por
 * eso este endpoint no necesita la lista blanca de {@code allowed-hosts}.</p>
 *
 * <p>Configuracion en {@code application.yml}:</p>
 * <pre>
 * proxy:
 *   pass:
 *     targets:
 *       rrhh: http://127.0.0.1:11102/api
 * </pre>
 *
 * <p>Con eso, {@code /proxy-gateway/pass/rrhh/auth/login} llega a
 * {@code http://127.0.0.1:11102/api/auth/login} conservando metodo, ruta,
 * query, headers y cuerpo.</p>
 *
 * <p>OJO con el valor: apuntar al {@code /api} y no a la raiz del backend es
 * deliberado. Si se apunta a la raiz, tamben quedan publicos {@code /docs} y
 * {@code /openapi.json}, que describen la API entera a cualquiera.</p>
 */
@Component
@ConfigurationProperties(prefix = "proxy.pass")
public class PassthroughProperties {

    /** alias -> URL base del servicio interno. Sin barra final. */
    private Map<String, String> targets = new LinkedHashMap<>();

    public Map<String, String> getTargets() {
        return targets;
    }

    public void setTargets(Map<String, String> targets) {
        this.targets = targets == null ? new LinkedHashMap<>() : targets;
    }

    /** Base configurada para el alias, sin barra final, o null si no existe. */
    public String baseDe(String alias) {
        if (alias == null || targets == null) return null;
        String base = targets.get(alias);
        if (base == null || base.isBlank()) return null;
        base = base.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }
}
