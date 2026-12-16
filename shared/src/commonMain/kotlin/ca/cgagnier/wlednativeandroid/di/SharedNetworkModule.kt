package ca.cgagnier.wlednativeandroid.di

import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApi
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApiEndpoints
import ca.cgagnier.wlednativeandroid.service.api.github.KtorGithubApiEndpoints
import ca.cgagnier.wlednativeandroid.service.ble.BleCentralProvider
import ca.cgagnier.wlednativeandroid.service.ble.BleIdentityProvider
import ca.cgagnier.wlednativeandroid.service.ble.BleRequestGateway
import ca.cgagnier.wlednativeandroid.service.ble.BleSessionManager
import ca.cgagnier.wlednativeandroid.service.ble.TransportConnectionFactory
import ca.cgagnier.wlednativeandroid.service.ble.WledBlePageClient
import ca.cgagnier.wlednativeandroid.service.ble.WledBlePushHub
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketClientFactory
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

internal val sharedNetworkModule: Module
    get() = module {
        single<Json> { defaultJson }
        single { BleCentralProvider() }
        single { BleIdentityProvider() }
        single { BleSessionManager(centralProvider = get(), scope = get(), json = get()) }
        single<BleRequestGateway> { get<BleSessionManager>() }
        single { WledBlePageClient(get()) }
        single { WledBlePushHub(sessions = get(), scope = get(), json = get()) }
        singleOf(::DeviceApiFactory)
        single { WebsocketClientFactory(get(), get(), get(IO_DISPATCHER)) }
        single<DeviceConnectionFactory> {
            TransportConnectionFactory(websockets = get(), sessions = get(), json = get())
        }
        single<GithubApiEndpoints> { KtorGithubApiEndpoints(get(), ioDispatcher = get(IO_DISPATCHER)) }
        singleOf(::GithubApi)
    }
