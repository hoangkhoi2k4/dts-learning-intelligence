package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UpdateChunkStatusRequestDto {

    @NotBlank(message = "Trạng thái hiệu lực không được để trống.")
    @Pattern(regexp = "VALID|EXPIRED|AMENDED", message = "Trạng thái phải là VALID, EXPIRED hoặc AMENDED.")
    private String validityStatus;
}
