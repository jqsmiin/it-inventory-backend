package org.example.itinventorybackend.dto;

public record UploadResponse(
        String fileName,
        String fileUrl,
        long fileSize
) {
}


