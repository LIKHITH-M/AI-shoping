package com.likhith.ecomproj.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AiChatRequest {
    private String conversationId;
    private String message;
    private String model;
    private Integer maxBudget;
    private String category;
}
