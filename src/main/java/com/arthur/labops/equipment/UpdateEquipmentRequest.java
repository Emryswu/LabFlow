package com.arthur.labops.equipment;

import java.time.LocalDate;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record UpdateEquipmentRequest(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Size(max = 50) String category,
        @NotBlank @Size(max = 120) String location,
        @Size(max = 100) String manufacturer,
        @Size(max = 100) String model,
        @Size(max = 80) String responsiblePerson,
        LocalDate purchaseDate,
        @Size(max = 500) String description,
        /** 为 null 时价格不变；改价永远不影响已经定好价的预约。 */
        @PositiveOrZero @Max(Equipment.MAX_HOURLY_PRICE_CENTS) Long hourlyPriceCents
) {
    public UpdateEquipmentRequest(String name, String category, String location,
                                  String manufacturer, String model, String responsiblePerson,
                                  LocalDate purchaseDate, String description) {
        this(name, category, location, manufacturer, model, responsiblePerson,
                purchaseDate, description, null);
    }
}
