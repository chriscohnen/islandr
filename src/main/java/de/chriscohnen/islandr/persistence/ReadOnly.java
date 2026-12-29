package de.chriscohnen.islandr.persistence;

import jakarta.interceptor.InterceptorBinding;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The transactions this method opens only read, so they do not queue ({@link TransactionQueue}).
 * For answers that have to come while a long change is in progress. A write in here would bring
 * back what the queue is for: it can fail when another transaction writes at that moment.
 */
@Inherited
@InterceptorBinding
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface ReadOnly {}
