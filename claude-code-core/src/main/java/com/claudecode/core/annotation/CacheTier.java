package com.claudecode.core.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Documents which prompt-caching tier a model request belongs to, so the
 * billing behavior of every non-main-loop LLM call site is readable at a
 * glance.
 *
 * <p>A tier answers one question: <b>will this request's prefix ever be
 * replayed verbatim by a later request?</b> Anthropic prompt caching bills
 * cache writes at 1.25x and cache reads at 0.1x, so a cache marker on a
 * never-replayed prefix is a pure 25% premium with zero hits.
 *
 * <p>Apply to the method or class that <b>builds</b> the request so the tier
 * sits next to the caching knobs it documents.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface CacheTier {

    /** The prompt-caching billing tier of the annotated request builder. */
    Tier value();

    /** The observable billing tiers for a model request. */
    enum Tier {
        /** Full caching; prefix is replayed by later requests (main loop, retry chains). */
        MAIN_LOOP,
        /** Forked main-conversation prefix with an uncached one-shot tail (skipCacheWrite). */
        FORKED_PREFIX,
        /** Standalone never-replayed prompt; no cache markers at all. */
        ONE_SHOT
    }
}