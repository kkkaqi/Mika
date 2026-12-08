package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.core.remote.RelayGateway

/** 配对失败的原因:网关拒绝了配对码,还是根本没连上网关。 */
enum class RelayFailure { PairingRejected, Generic }

/**
 * 只有「配对」这一步里网关明确拒绝(401/403)才算配对码问题;连不上、网关返回别的错、返回内容不对都按通用失败。
 * 开关、解除配对这些操作失败时一律走通用提示,不受影响。
 */
internal fun relayFailure(pairing: Boolean, e: Throwable): RelayFailure =
    if (pairing && e is RelayGateway.Failure && e.unauthorized) RelayFailure.PairingRejected else RelayFailure.Generic
