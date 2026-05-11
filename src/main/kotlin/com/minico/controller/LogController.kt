package com.minico.controller

import com.minico.service.LogService
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@RestController
@RequestMapping("/api/logs")
class LogController(private val logService: LogService) {

    @GetMapping("/{serviceName}/files")
    fun listFiles(@PathVariable serviceName: String) =
        mapOf("files" to logService.listLogFiles(serviceName))

    @GetMapping("/{serviceName}")
    fun getLogs(
        @PathVariable serviceName: String,
        @RequestParam(required = false) level: String?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(defaultValue = "200") lines: Int,
        @RequestParam(required = false) file: String?,
    ) = logService.readLogs(serviceName, level, keyword, lines, file)

    @GetMapping("/{serviceName}/tail", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun tailLog(@PathVariable serviceName: String): SseEmitter {
        val emitter = SseEmitter(0L)
        logService.tailLog(serviceName, emitter)
        return emitter
    }
}
