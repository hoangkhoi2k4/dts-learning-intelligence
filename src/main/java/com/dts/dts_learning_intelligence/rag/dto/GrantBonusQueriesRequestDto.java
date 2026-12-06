package com.dts.dts_learning_intelligence.rag.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.*;

import java.time.LocalDate;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GrantBonusQueriesRequestDto {

    private LocalDate date;

    @Min(value = 1, message = "Số lượt gia hạn phải từ 1 trở lên")
    @Max(value = 500, message = "Số lượt gia hạn mỗi lần không quá 500")
    private int addQueries;

    @Size(max = 255, message = "Ghi chú không vượt quá 255 ký tự")
    private String reason;
}
