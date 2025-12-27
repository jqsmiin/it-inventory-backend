package org.example.itinventorybackend.service;

import org.example.itinventorybackend.dto.UploadResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class UploadService {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final WebClient uploadThingClient;
    private final WebClient.Builder webClientBuilder;
    private final String routeSlug;

    public UploadService(
            WebClient.Builder webClientBuilder,
            @Value("${uploadthing.base-url}") String uploadThingBaseUrl,
            @Value("${uploadthing.route-slug}") String routeSlug
    ) {
        this.webClientBuilder = webClientBuilder;
        this.uploadThingClient = webClientBuilder.baseUrl(uploadThingBaseUrl).build();
        this.routeSlug = routeSlug;
    }

    public UploadResponse upload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Missing file");
        }

        String secret = readUploadThingSecret();
        String fileName = Objects.requireNonNullElse(file.getOriginalFilename(), "upload.bin");
        String contentType = Objects.requireNonNullElse(file.getContentType(), MediaType.APPLICATION_OCTET_STREAM_VALUE);
        String customId = routeSlug + ":" + UUID.randomUUID();

        PresignedUpload presignedUpload = requestPresignedUpload(secret, fileName, file.getSize(), contentType, customId);
        uploadToPresignedUrl(presignedUpload, fileName, contentType, file);

        return new UploadResponse(fileName, presignedUpload.fileUrl(), file.getSize());
    }

    private String readUploadThingSecret() {
        String secret = System.getenv("UPLOADTHING_SECRET");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("UPLOADTHING_SECRET environment variable is missing");
        }
        return secret;
    }

    private PresignedUpload requestPresignedUpload(
            String secret,
            String fileName,
            long fileSize,
            String contentType,
            String customId
    ) {
        Map<String, Object> fileObj = new HashMap<>();
        fileObj.put("name", fileName);
        fileObj.put("size", fileSize);
        fileObj.put("type", contentType);
        fileObj.put("customId", customId);

        Map<String, Object> body = new HashMap<>();
        body.put("files", List.of(fileObj));
        body.put("acl", "public-read");
        body.put("metadata", null);
        body.put("contentDisposition", "inline");

        Map<?, ?> response = uploadThingClient
                .post()
                .uri("/v6/uploadFiles")
                .contentType(MediaType.APPLICATION_JSON)
                .header("x-uploadthing-api-key", secret)
                .header("x-uploadthing-version", "6.4.0")
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(msg -> new RuntimeException("UploadThing presign failed: HTTP " + r.statusCode().value() + " " + msg)))
                .bodyToMono(Map.class)
                .block(REQUEST_TIMEOUT);

        if (response == null) {
            throw new RuntimeException("UploadThing presign failed: empty response");
        }

        Object dataObj = response.get("data");
        if (!(dataObj instanceof List<?> dataList) || dataList.isEmpty() || !(dataList.getFirst() instanceof Map<?, ?> first)) {
            throw new RuntimeException("UploadThing presign failed: missing data");
        }

        String url = asString(first.get("url"));
        String fileUrl = asString(first.get("fileUrl"));
        Object fieldsObj = first.get("fields");
        if (url == null || fileUrl == null || !(fieldsObj instanceof Map<?, ?> fields)) {
            throw new RuntimeException("UploadThing presign failed: missing url/fields/fileUrl");
        }

        Map<String, String> stringFields = new HashMap<>();
        for (Map.Entry<?, ?> e : fields.entrySet()) {
            String k = asString(e.getKey());
            String v = asString(e.getValue());
            if (k != null && v != null) {
                stringFields.put(k, v);
            }
        }

        if (stringFields.isEmpty()) {
            throw new RuntimeException("UploadThing presign failed: fields empty");
        }

        return new PresignedUpload(url, fileUrl, stringFields);
    }

    private void uploadToPresignedUrl(PresignedUpload presigned, String fileName, String contentType, MultipartFile file) {
        MultipartBodyBuilder multipart = new MultipartBodyBuilder();
        presigned.fields().forEach(multipart::part);

        ByteArrayResource resource;
        try {
            resource = new ByteArrayResource(file.getBytes()) {
                @Override
                public String getFilename() {
                    return fileName;
                }
            };
        } catch (IOException e) {
            throw new RuntimeException("Failed to read file bytes", e);
        }

        multipart.part("file", resource)
                .filename(fileName)
                .contentType(MediaType.parseMediaType(contentType));

        WebClient presignedClient = webClientBuilder.build();
        presignedClient
                .post()
                .uri(URI.create(presigned.url()))
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart.build()))
                .retrieve()
                .onStatus(HttpStatusCode::isError, r -> r.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(msg -> new RuntimeException("Presigned upload failed: HTTP " + r.statusCode().value() + " " + msg)))
                .toBodilessEntity()
                .block(REQUEST_TIMEOUT);
    }

    private static String asString(Object value) {
        return (value instanceof String s) ? s : null;
    }

    private record PresignedUpload(String url, String fileUrl, Map<String, String> fields) {
    }
}


