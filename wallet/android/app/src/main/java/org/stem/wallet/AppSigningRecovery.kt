package org.stem.wallet

internal sealed interface AppSigningRecovery {
    val wallet: String
    val scope: String
    val id: String
    val title: String
    val result: String
    val account: Int?

    fun canSave(book: AppBook): Boolean
    fun save(book: AppBook): AppBook

    data class External(
        override val wallet: String,
        val request: ExternalContract,
        val signed: ExternalContract,
    ) : AppSigningRecovery {
        override val scope get() = request.scope
        override val id get() = request.id
        override val title get() = request.title
        override val account get() = signed.account
        override val result get() = checkNotNull(signed.result)

        override fun canSave(book: AppBook) = request in book.contracts || signed in book.contracts

        override fun save(book: AppBook): AppBook {
            check(canSave(book)) { "The saved request has changed." }
            return book.copy(contracts = book.contracts.map { if (it == request) signed else it })
        }
    }

    data class Website(
        override val wallet: String,
        val grant: AppGrant,
        val request: AppRequest,
        val signed: AppRequest,
    ) : AppSigningRecovery {
        override val scope get() = grant.scope
        override val id get() = request.id
        override val title get() = request.title
        override val account get() = grant.account
        override val result get() = checkNotNull(signed.signed)

        override fun canSave(book: AppBook) = grant in book.grants && (request in book.requests || signed in book.requests)

        override fun save(book: AppBook): AppBook {
            check(canSave(book)) { "The saved request has changed." }
            return book.update(signed)
        }
    }
}
