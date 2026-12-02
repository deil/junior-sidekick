package com.github.uncomplexco.sidekick.application.core

import java.time.Instant

data class Session(val id: Long, val uid: String, val projectId: Long?, val startedAt: Instant)
