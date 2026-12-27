package com.github.uncomplexco.sidekick

import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.PropertySource
import org.springframework.scheduling.annotation.EnableScheduling

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Import(SidekickConfiguration::class)
annotation class EnableSidekick

@Configuration
@ComponentScan(
    basePackages =
        [
            "com.github.uncomplexco.sidekick.application",
            "com.github.uncomplexco.sidekick.usecases",
            "com.github.uncomplexco.sidekick.adapters.files",
            "com.github.uncomplexco.sidekick.adapters.chat",
            "com.github.uncomplexco.sidekick.adapters.discord",
            "com.github.uncomplexco.sidekick.adapters.git",
            "com.github.uncomplexco.sidekick.adapters.http.tasks",
            "com.github.uncomplexco.sidekick.adapters.http.webui",
            "com.github.uncomplexco.sidekick.adapters.jgit",
            "com.github.uncomplexco.sidekick.adapters.koog",
            "com.github.uncomplexco.sidekick.adapters.mcp",
            "com.github.uncomplexco.sidekick.adapters.sandbox",
            "com.github.uncomplexco.sidekick.adapters.slack",
            "com.github.uncomplexco.sidekick.adapters.spring",
            "com.github.uncomplexco.sidekick.adapters.sqlite",
        ]
)
@EnableScheduling
@PropertySource("classpath:META-INF/sidekick-defaults.properties")
internal class SidekickConfiguration {
    @Bean(destroyMethod = "close") fun sidekickCoroutineScope() = SidekickCoroutineScope()

    @Bean
    fun chatPlatformAdapterFactory(adapters: ObjectProvider<ChatPlatformAdapter>) =
        ChatPlatformAdapterFactory(adapters)

    @Bean
    fun inbox(
        scope: SidekickCoroutineScope,
        items: InboxRepository,
        sessions: SessionsRepository,
        projects: ProjectsRepository,
        turns: TurnCoordinator,
        chatAdapters: ChatPlatformAdapterFactory,
    ): Inbox =
        Inbox(
            scope,
            items,
            sessions,
            projects,
            chatAdapters,
            handleBatch = { session, items, chat, inbox ->
                turns.runIncoming(session, items, chat.platform, inbox)
            },
        )
}
