package de.chriscohnen.islandr.persistence;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;

/** Runs before the {@code @Transactional} interceptor (PLATFORM_BEFORE + 200), which opens the transaction. */
@ReadOnly
@Interceptor
@Priority(Interceptor.Priority.PLATFORM_BEFORE + 100)
class ReadOnlyInterceptor {

    @Inject TransactionQueue queue;

    @AroundInvoke
    Object dontQueue(InvocationContext call) throws Exception {
        return queue.withoutQueueing(call::proceed);
    }
}
