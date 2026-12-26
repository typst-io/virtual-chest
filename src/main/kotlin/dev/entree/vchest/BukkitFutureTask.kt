package dev.entree.vchest

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

fun <A, B> CompletableFuture<A>.map(f: (A) -> B): CompletableFuture<B> {
    return thenApplyAsync(f, chestPlugin.syncExecutor)
}

fun <A, B> CompletableFuture<A>.flatMap(f: (A) -> CompletableFuture<B>): CompletableFuture<B> {
    return thenComposeAsync(f, chestPlugin.syncExecutor)
}

/** The original failure, without the wrappers that [CompletableFuture] adds. */
internal fun Throwable.unwrapCompletion(): Throwable {
    var current = this
    while (current is CompletionException || current is ExecutionException) {
        current = current.cause ?: break
    }
    return current
}
