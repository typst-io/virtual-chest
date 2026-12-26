package dev.entree.vchest.dbms

/**
 * The chest is no longer leased by the caller. The attempt that threw this wrote nothing.
 */
class LeaseLostException(message: String) : RuntimeException(message)

/**
 * The save failed before its commit was started, so this attempt certainly wrote nothing.
 * Any other failure of a save, except [LeaseLostException], leaves the outcome unknown.
 */
class ChestNotSavedException(
    override val cause: Throwable,
) : RuntimeException("The chest was not saved: $cause", cause)
