package com.github.uncomplexco.sidekick.adapters.discord

import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageHistory
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.requests.RestAction
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.MessageEditAction
import net.dv8tion.jda.api.requests.restaction.ThreadChannelAction
import net.dv8tion.jda.api.utils.FileUpload
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.withSettings

internal class DiscordJdaTestGateway {
    val jda = mock(JDA::class.java)
    val createdThreads = CopyOnWriteArrayList<Pair<String, String>>()
    val reactions = CopyOnWriteArrayList<Reaction>()
    val sendAllowedMentions = CopyOnWriteArrayList<Set<Message.MentionType>?>()
    val editAllowedMentions = CopyOnWriteArrayList<Set<Message.MentionType>?>()
    private val guild = mock(Guild::class.java)

    data class Reaction(
        val channelId: String,
        val messageId: String,
        val emoji: String,
        val add: Boolean,
    )

    init {
        val bot = mock(SelfUser::class.java)
        `when`(bot.id).thenReturn("999")
        `when`(bot.name).thenReturn("Sidekick")
        `when`(jda.selfUser).thenReturn(bot)
        `when`(guild.id).thenReturn("700")
    }

    fun dm(id: String): PrivateChannel {
        val channel =
            mock(
                PrivateChannel::class.java,
                withSettings().extraInterfaces(MessageChannelUnion::class.java),
            )
        `when`(channel.id).thenReturn(id)
        return channel
    }

    fun guildChannel(id: String): TextChannel {
        val channel =
            mock(
                TextChannel::class.java,
                withSettings()
                    .extraInterfaces(
                        MessageChannelUnion::class.java,
                        IThreadContainerUnion::class.java,
                    ),
            )
        `when`(channel.id).thenReturn(id)
        `when`(channel.name).thenReturn("channel-$id")
        `when`(channel.type).thenReturn(ChannelType.TEXT)
        `when`(channel.guild).thenReturn(guild)
        return channel
    }

    fun guildMention(
        id: String,
        channel: TextChannel,
        startedThread: ThreadChannel? = null,
    ): MessageReceivedEvent {
        val message = historyMessage(id, "<@999> hello")
        `when`(message.idLong).thenReturn(id.toLong())
        `when`(message.channel).thenReturn(channel as MessageChannelUnion)
        `when`(message.startedThread).thenReturn(startedThread)
        return MessageReceivedEvent(jda, 1, message)
    }

    fun thread(id: String): ThreadChannel {
        val channel =
            mock(
                ThreadChannel::class.java,
                withSettings().extraInterfaces(MessageChannelUnion::class.java),
            )
        `when`(channel.id).thenReturn(id)
        return channel
    }

    fun createThread(
        parent: IThreadContainer,
        starterId: String,
        thread: ThreadChannel,
        beforeCreate: () -> Unit = {},
    ) {
        val action = mock(ThreadChannelAction::class.java)
        `when`(action.complete()).thenAnswer {
            createdThreads += parent.id to starterId
            beforeCreate()
            thread
        }
        `when`(parent.createThreadChannel("Sidekick", starterId)).thenReturn(action)
    }

    fun registerThread(thread: ThreadChannel, parent: TextChannel) {
        `when`(thread.parentChannel).thenReturn(parent as IThreadContainerUnion)
        `when`(jda.getThreadChannelById(thread.id)).thenReturn(thread)
    }

    fun send(channel: MessageChannel, onSend: (String) -> DiscordSentMessage) {
        `when`(channel.sendMessage(anyString())).thenAnswer { call ->
            val text = call.getArgument<String>(0)
            val action = mock(MessageCreateAction::class.java, RETURNS_SELF)
            var allowedMentions: Set<Message.MentionType>? = null
            `when`(action.setAllowedMentions(any())).thenAnswer {
                allowedMentions = it.getArgument<Collection<Message.MentionType>>(0).toSet()
                action
            }
            `when`(action.complete()).thenAnswer {
                sendAllowedMentions += allowedMentions
                sentMessage(onSend(text))
            }
            action
        }
    }

    fun upload(channel: MessageChannel, onUpload: (FileUpload) -> DiscordSentMessage) {
        `when`(channel.sendFiles(any(FileUpload::class.java))).thenAnswer { call ->
            val file = call.getArgument<FileUpload>(0)
            val action = mock(MessageCreateAction::class.java, RETURNS_SELF)
            `when`(action.complete()).thenAnswer { sentMessage(onUpload(file)) }
            action
        }
    }

    fun edit(channel: MessageChannel, onEdit: (String, String) -> Unit) {
        `when`(channel.editMessageById(anyString(), anyString())).thenAnswer { call ->
            val id = call.getArgument<String>(0)
            val text = call.getArgument<String>(1)
            val action = mock(MessageEditAction::class.java, RETURNS_SELF)
            var allowedMentions: Set<Message.MentionType>? = null
            `when`(action.setAllowedMentions(any())).thenAnswer {
                allowedMentions = it.getArgument<Collection<Message.MentionType>>(0).toSet()
                action
            }
            `when`(action.complete()).thenAnswer {
                editAllowedMentions += allowedMentions
                onEdit(id, text)
                sentMessage(DiscordSentMessage(id, 1_000))
            }
            action
        }
    }

    fun typing(channel: MessageChannel): CompletableDeferred<String> {
        val sent = CompletableDeferred<String>()
        val action =
            action<Void?> {
                sent.complete(channel.id)
                null
            }
        `when`(channel.sendTyping()).thenReturn(action)
        return sent
    }

    fun recordReactions(channel: MessageChannel) {
        `when`(channel.addReactionById(anyString(), any(Emoji::class.java))).thenAnswer { call ->
            action<Void?> {
                reactions +=
                    Reaction(channel.id, call.getArgument(0), call.getArgument<Emoji>(1).name, true)
                null
            }
        }
        `when`(channel.removeReactionById(anyString(), any(Emoji::class.java))).thenAnswer { call ->
            action<Void?> {
                reactions +=
                    Reaction(
                        channel.id,
                        call.getArgument(0),
                        call.getArgument<Emoji>(1).name,
                        false,
                    )
                null
            }
        }
    }

    fun history(channel: MessageChannel, vararg messages: Message) {
        val history = mock(MessageHistory::class.java)
        `when`(channel.history).thenReturn(history)
        val action = action { messages.toList() }
        `when`(history.retrievePast(anyInt())).thenReturn(action)
    }

    fun historyMessage(id: String, text: String): Message {
        val author = mock(User::class.java)
        `when`(author.id).thenReturn("500")
        `when`(author.name).thenReturn("User")
        val message = sentMessage(DiscordSentMessage(id, 1_000))
        `when`(message.author).thenReturn(author)
        `when`(message.contentRaw).thenReturn(text)
        return message
    }

    fun sentMessage(sent: DiscordSentMessage): Message {
        val message = mock(Message::class.java)
        `when`(message.id).thenReturn(sent.id)
        `when`(message.timeCreated)
            .thenReturn(Instant.ofEpochMilli(sent.createdAtMs).atOffset(ZoneOffset.UTC))
        return message
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> action(complete: () -> T): RestAction<T> {
        val action = mock(RestAction::class.java) as RestAction<T>
        `when`(action.complete()).thenAnswer { complete() }
        return action
    }
}
