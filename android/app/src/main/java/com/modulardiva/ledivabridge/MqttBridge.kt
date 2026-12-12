package com.modulardiva.ledivabridge

import android.os.Handler
import android.os.Looper
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.MqttGlobalPublishFilter
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientBuilder
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5ConnAckException
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAckReasonCode
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAck
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The phone's single MQTT connection (HiveMQ client, MQTT 5).
 *
 * - WSS (Cloudflare) or plain TCP (LAN / Tailscale), chosen in settings
 * - Keepalive 30 s (Cloudflare drops idle WebSockets after ~100 s)
 * - Reconnects by itself (1 s → 30 s), except after a wrong username/password
 * - Last Will: lediva/bridge/<phoneId>/status = "offline" (retained)
 *
 * The HiveMQ client calls back on its own network threads; every callback here is
 * passed on to the [Listener] on the main thread.
 */
class MqttBridge(private val listener: Listener) {

    interface Listener {
        fun onMqttConnected()
        /** willRetry = the client is reconnecting by itself. */
        fun onMqttDisconnected(reason: String?, willRetry: Boolean)
        fun onMqttMessage(topic: String, payload: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var client: Mqtt5AsyncClient? = null

    /** One per connect() call, so callbacks from an old, replaced client are ignored. */
    private class Session { @Volatile var stopped = false }
    @Volatile private var session: Session? = null

    private fun post(s: Session, action: () -> Unit) {
        main.post { if (s === session) action() }
    }

    val isConnected: Boolean get() = client?.state?.isConnected == true

    fun connect(
        settings: MqttSettings,
        password: String,
        clientId: String,
        willTopic: String,
    ) {
        session?.stopped = true
        client?.disconnect()
        val s = Session()
        session = s

        var builder: Mqtt5ClientBuilder = MqttClient.builder()
            .useMqttVersion5()
            .identifier(clientId)
            .serverHost(settings.host)
            .serverPort(settings.port)
            .automaticReconnect()
                .initialDelay(1, TimeUnit.SECONDS)
                .maxDelay(30, TimeUnit.SECONDS)
                .applyAutomaticReconnect()
            .addConnectedListener { post(s) { listener.onMqttConnected() } }
            .addDisconnectedListener { ctx ->
                val cause = ctx.cause
                val badLogin = cause is Mqtt5ConnAckException &&
                    cause.mqttMessage.reasonCode in setOf(
                        Mqtt5ConnAckReasonCode.NOT_AUTHORIZED,
                        Mqtt5ConnAckReasonCode.BAD_USER_NAME_OR_PASSWORD,
                    )
                val stop = badLogin || s.stopped
                if (stop) ctx.reconnector.reconnect(false)
                val reason = when {
                    s.stopped -> null
                    badLogin -> "Login refused: check username and password"
                    else -> cause.message ?: cause.javaClass.simpleName
                }
                post(s) { listener.onMqttDisconnected(reason, willRetry = !stop) }
            }

        if (settings.useWss) {
            builder = builder
                .sslWithDefaultConfig()
                .webSocketConfig()
                    .serverPath(settings.path.trimStart('/'))
                    .applyWebSocketConfig()
        }

        val c = builder.buildAsync()
        client = c

        // Every incoming message, from any subscription.
        c.publishes(MqttGlobalPublishFilter.ALL) { publish ->
            val topic = publish.topic.toString()
            val payload = String(publish.payloadAsBytes, Charsets.UTF_8)
            post(s) { listener.onMqttMessage(topic, payload) }
        }

        c.connectWith()
            .cleanStart(false)                 // keep the session (and queued QoS 1 commands) across short drops
            .sessionExpiryInterval(300)
            .keepAlive(30)
            .simpleAuth()
                .username(settings.username)
                .password(password.toByteArray(Charsets.UTF_8))
                .applySimpleAuth()
            .willPublish()
                .topic(willTopic)
                .payload("offline".toByteArray())
                .qos(MqttQos.AT_LEAST_ONCE)
                .retain(true)
                .applyWillPublish()
            .send()
        // Success and failure both arrive through the listeners above.
    }

    /** Clean shutdown: publish the "offline" message ourselves first, then disconnect. */
    fun disconnect(offlineTopic: String) {
        val c = client ?: return
        session?.stopped = true
        session = null
        val bye = if (c.state.isConnected) publish(offlineTopic, "offline", retain = true) else null
        if (bye != null) {
            bye.whenComplete { _, _ -> c.disconnect() }
        } else {
            c.disconnect()
        }
        client = null
    }

    /** Returns null (message not sent) when not connected, so nothing piles up while offline. */
    fun publish(topic: String, payload: String, retain: Boolean = false, qos: MqttQos = MqttQos.AT_LEAST_ONCE): CompletableFuture<Mqtt5PublishResult>? {
        val c = client ?: return null
        if (!c.state.isConnected) return null
        return c.publishWith()
            .topic(topic)
            .payload(payload.toByteArray(Charsets.UTF_8))
            .qos(qos)
            .retain(retain)
            .send()
    }

    fun subscribe(filter: String): CompletableFuture<Mqtt5SubAck>? {
        val c = client ?: return null
        return c.subscribeWith().topicFilter(filter).qos(MqttQos.AT_LEAST_ONCE).send()
    }

    fun unsubscribe(filter: String) {
        client?.unsubscribeWith()?.topicFilter(filter)?.send()
    }
}
