package com.xingzhi.bootstrap

/** Current verdict from [BootstrapSession]. Only [Valid] permits access to the app. */
sealed interface BootstrapState {
    data object Checking : BootstrapState

    data object Valid : BootstrapState

    data class Failed(
        val error: Throwable,
        val serialNumber: String?,
        val revision: Long?,
    ) : BootstrapState
}
