package de.chriscohnen.islandr.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class IpAddressValidator implements ConstraintValidator<ValidIpAddress, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext ctx) {
        if (value == null || value.isBlank()) return true; // null/blank allowed; use @NotBlank to require
        // A literal only: a host name would pass getByName and end up in a firewall rule.
        return IpLiteral.isIp(value.trim());
    }
}
