package io.floci.aws.core.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The generated IAM operation a REST controller, or one of its methods, serves when AWS has no model for its route. A
 * method's annotation is read before its class's.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface IamOperation {

    String namespace();

    String operation();
}
