package com.ewalletlab.userservice.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import com.ewalletlab.userservice.domain.Merchant;
import java.util.UUID;

public record RegisterMerchantRequest(
    @NotNull(message = "userId không được để trống")
    UUID userId,

    @NotBlank(message = "Tên cửa hàng không được để trống")
    @Size(max = Merchant.NAME_MAX_LENGTH, message = "Tên cửa hàng tối đa 255 ký tự")
    String merchantName,

    @NotBlank(message = "Ngành nghề kinh doanh không được để trống")
    @Size(max = Merchant.CATEGORY_MAX_LENGTH, message = "Ngành nghề kinh doanh tối đa 255 ký tự")
    String businessCategory
) {
}
