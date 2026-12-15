package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LockUserAiRequestDto {

    /**
     * Số ngày khóa tạm thời (mặc định 1 ngày nếu không truyền và không chọn vĩnh viễn).
     */
    @Min(value = 1, message = "Số ngày khóa tối thiểu là 1 ngày.")
    @Max(value = 3650, message = "Số ngày khóa tạm thời tối đa là 3650 ngày.")
    private Integer durationDays;

    private boolean permanent;

    @Size(max = 500, message = "Lý do khóa không vượt quá 500 ký tự.")
    private String reason;
}
