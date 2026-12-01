package com.xiaozhi.common.annotation;

import com.xiaozhi.common.model.req.UserCheckReq;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TelTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private Set<ConstraintViolation<UserCheckReq>> check(String tel) {
        UserCheckReq req = new UserCheckReq();
        req.setTel(tel);
        return validator.validate(req);
    }

    @Test
    void acceptsMainlandMobileNumbers() {
        assertThat(check("13800138000")).isEmpty();
    }

    @Test
    void rejectsOtherFormatsWithOneMessage() {
        assertThat(check("12800138000")).extracting(ConstraintViolation::getMessage).containsExactly("手机号格式不正确");
        assertThat(check("1380013800")).hasSize(1);
    }

    @Test
    void leavesAbsentNumbersToOtherConstraints() {
        assertThat(check(null)).isEmpty();
    }
}
