package io.floci.aws.core.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The error model a controller's endpoint answers a request IAM refuses in, in place of its AWS protocol's. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface AccessDeniedIn {

    Class<? extends AccessDeniedModel> value();
}
