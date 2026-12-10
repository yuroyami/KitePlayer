@file:OptIn(kotlin.ExperimentalStdlibApi::class)
@file:Suppress("DEPRECATION")

package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.spi.MediaIoProviders
import kotlin.native.EagerInitialization

// Apple has no service discovery, so the module registers its provider when the binary loads.
@EagerInitialization
private val smbRegistration: Unit = MediaIoProviders.register(SmbMediaIoResolverProvider())
