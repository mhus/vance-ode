/*
 * Copyright 2026 Mike Hummel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package de.mhus.vance.ode.kit;

import de.mhus.vance.ode.inbound.OdeBadRequestException;
import de.mhus.vance.ode.inbound.OdeErrorResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The endpoint Vancetope fetches a kit from, over the published
 * {@link KitSource} beans.
 *
 * <p>Everything here is boundary work — route, validate, pack, hand over.
 *
 * <p><b>Build is a POST</b> although it changes nothing here, because the
 * request carries a structured body — and because a url is where caches and
 * access logs keep things, which is the wrong place for the name of a tenant.
 */
@RestController
@RequestMapping("${vance.ode.kit.path:/kit}")
@Slf4j
public class OdeKitController {

    private final SortedMap<String, KitSource> sources;
    private final VanceOdeKitProperties properties;

    public OdeKitController(List<KitSource> sources, VanceOdeKitProperties properties) {
        this.properties = properties;
        SortedMap<String, KitSource> byId = new TreeMap<>();
        for (KitSource source : sources) {
            KitSource clash = byId.put(source.id(), source);
            if (clash != null) {
                // Served by whichever came last would make one of them silently
                // unreachable.
                throw new IllegalStateException("two kit sources both use id '" + source.id()
                        + "': " + clash.getClass().getName() + " and " + source.getClass().getName());
            }
        }
        this.sources = byId;
        log.info("Ode kit endpoint serving {} kit(s): {}", byId.size(), byId.keySet());
    }

    /**
     * Build one kit and hand it over as a zip.
     *
     * <p>An unknown kit is a 400, not a 404: the caller named something this
     * application does not serve, and it is expected to back off from a server
     * error but to fix a request it got wrong.
     */
    @PostMapping("/build")
    public ResponseEntity<byte[]> build(@RequestBody OdeKitBuildRequest request) {
        if (request == null || request.kit() == null || request.kit().isBlank()) {
            throw new OdeBadRequestException("kit is required");
        }
        if (request.tenant() == null || request.tenant().isBlank()) {
            // Not used for anything here by default, but a request that cannot
            // say where it is going cannot be reasoned about in a log either,
            // and that is the reason the field exists.
            throw new OdeBadRequestException("tenant is required");
        }
        KitSource source = sources.get(request.kit());
        if (source == null) {
            throw new OdeBadRequestException("this application does not serve kit='"
                    + request.kit() + "'; it serves " + sources.keySet());
        }

        log.debug("Building kit '{}' for {}/{} of instance '{}'",
                request.kit(), request.tenant(), request.project(), request.instance());

        byte[] archive = pack(source.build(request), request.kit());
        if (archive.length > properties.getMaxBundleBytes()) {
            throw new BundleTooLargeException("kit '" + request.kit() + "' packs to "
                    + archive.length + " bytes, over the configured limit of "
                    + properties.getMaxBundleBytes());
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + request.kit() + ".zip\"")
                .body(archive);
    }

    /**
     * Pack the bundle, entries sorted and without timestamps.
     *
     * <p>Both on purpose: the same bundle packed twice produces the same bytes,
     * so an archive that differs from the previous one means the content did.
     */
    private static byte[] pack(OdeKitBundle bundle, String kitId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : new TreeMap<>(bundle.files()).entrySet()) {
                ZipEntry entry = new ZipEntry(e.getKey());
                entry.setTime(0L);
                zip.putNextEntry(entry);
                zip.write(e.getValue());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to pack kit '" + kitId + "'", e);
        }
        return out.toByteArray();
    }

    /** A kit that packs to more than the operator allows over the wire. */
    static final class BundleTooLargeException extends RuntimeException {
        BundleTooLargeException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(OdeBadRequestException.class)
    public ResponseEntity<OdeErrorResponse> onBadRequest(OdeBadRequestException e) {
        return ResponseEntity.badRequest()
                .body(new OdeErrorResponse("bad_request", e.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<OdeErrorResponse> onUnreadableBody(HttpMessageNotReadableException e) {
        log.debug("Unreadable kit build body", e);
        return ResponseEntity.badRequest()
                .body(new OdeErrorResponse("bad_request", "request body is not valid JSON"));
    }

    /**
     * A kit over the size limit. 413, not 500 — waiting changes nothing about
     * it, and a reader that reads it as an outage retries a request that cannot
     * begin to succeed until somebody edits either the kit or the limit.
     */
    @ExceptionHandler(BundleTooLargeException.class)
    public ResponseEntity<OdeErrorResponse> onBundleTooLarge(BundleTooLargeException e) {
        log.error("Ode kit: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new OdeErrorResponse("bundle_too_large", e.getMessage()));
    }

    /**
     * Anything a source itself threw. 500 with a body of our own, deliberately:
     * without this the exception escapes into whatever the host application
     * does with unhandled ones, and a host that answers 200 with its own error
     * page would have the reader unpack it as a zip. The cause is also logged
     * here, which is the only place that knows which source it was.
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<OdeErrorResponse> onSourceFailure(RuntimeException e) {
        log.error("Ode kit: the source failed to answer", e);
        return ResponseEntity.internalServerError()
                .body(new OdeErrorResponse("source_failed", OdeBadRequestException.describe(e)));
    }
}
