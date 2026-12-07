package no.novari.flyt.conexus.gateway

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ConexusGatewayApplication

fun main(args: Array<String>) {
    runApplication<ConexusGatewayApplication>(*args)
}
