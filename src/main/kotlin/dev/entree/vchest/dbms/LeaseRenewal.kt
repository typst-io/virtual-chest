package dev.entree.vchest.dbms

/**
 * Outcome of renewing a set of leases. Leases that were already saved or released appear in none of the sets.
 *
 * @property renewed leases whose expiration was extended
 * @property lost leases that now belong to somebody else
 * @property failed leases whose state is unknown because of a database error; these are not lost
 */
data class LeaseRenewal(
    val renewed: Set<ChestLease>,
    val lost: Set<ChestLease>,
    val failed: Set<ChestLease>,
)
