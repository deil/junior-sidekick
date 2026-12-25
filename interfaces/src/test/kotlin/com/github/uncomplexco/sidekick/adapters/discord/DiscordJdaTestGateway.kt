package com.github.uncomplexco.sidekick.adapters.discord

import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageHistory
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.entities.channel.unions.GuildMessageChannelUnion
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException
import net.dv8tion.jda.api.requests.ErrorResponse
import net.dv8tion.jda.api.requests.Response
import net.dv8tion.jda.api.requests.RestAction
import net.dv8tion.jda.api.requests.restaction.CacheRestAction
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.MessageEditAction
import net.dv8tion.jda.api.requests.restaction.ThreadChannelAction
import net.dv8tion.jda.api.utils.FileUpload
import net.dv8tion.jda.api.utils.data.DataObject
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.withSettings

internal class DiscordJdaTestGateway(guildId: String = "700") {
    val jda = mock(JDA::class.java)
    val threadCreationAttempts = CopyOnWriteArrayList<Pair<String, String>>()
    val createdThreads = CopyOnWriteArrayList<Pair<String, String>>()
    val starterMessageReads = CopyOnWriteArrayList<Pair<String, String>>()
    val reactions = CopyOnWriteArrayList<Reaction>()
    val sendAllowedMentions = CopyOnWriteArrayList<Set<Message.MentionType>?>()
    val editAllowedMentions = CopyOnWriteArrayList<Set<Message.MentionType>?>()
    private val guild = mock(Guild::class.java)
    private val guildChannels = ConcurrentHashMap<String, GuildMessageChannel>()
    private val privateChannels = ConcurrentHashMap<String, PrivateChannel>()
    private val activeThreads = ConcurrentHashMap<String, ThreadChannel>()
    private val cachedThreads = ConcurrentHashMap<String, ThreadChannel>()
    private val starterThreads = ConcurrentHashMap.newKeySet<Pair<String, String>>()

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
        `when`(guild.id).thenReturn(guildId)
        `when`(jda.getChannelById(any<Class<GuildMessageChannel>>(), anyString())).thenAnswer {
            guildChannels[it.getArgument<String>(1)]
        }
        `when`(jda.getPrivateChannelById(anyString())).thenAnswer {
            privateChannels[it.getArgument<String>(0)]
        }
        `when`(jda.getThreadChannelById(anyString())).thenAnswer {
            cachedThreads[it.getArgument<String>(0)]
        }
        val retrieveActiveThreads = action {
            cachedThreads.putAll(activeThreads)
            activeThreads.values.toList()
        }
        `when`(guild.retrieveActiveThreads()).thenReturn(retrieveActiveThreads)
    }

    fun dm(id: String): PrivateChannel {
        val channel =
            mock(
                PrivateChannel::class.java,
                withSettings().extraInterfaces(MessageChannelUnion::class.java),
            )
        `when`(channel.id).thenReturn(id)
        `when`(channel.name).thenReturn("dm-$id")
        `when`(channel.type).thenReturn(ChannelType.PRIVATE)
        privateChannels[id] = channel
        return channel
    }

    fun evictDm(id: String) {
        privateChannels.remove(id)
    }

    fun allowReopeningDm(userId: String, channel: PrivateChannel) {
        @Suppress("UNCHECKED_CAST")
        val action = mock(CacheRestAction::class.java) as CacheRestAction<PrivateChannel>
        `when`(action.complete()).thenAnswer {
            privateChannels[channel.id] = channel
            channel
        }
        `when`(jda.openPrivateChannelById(userId)).thenReturn(action)
    }

    fun guildChannel(id: String, name: String = "channel-$id"): TextChannel {
        val channel =
            mock(
                TextChannel::class.java,
                withSettings()
                    .extraInterfaces(
                        MessageChannelUnion::class.java,
                        IThreadContainerUnion::class.java,
                        GuildMessageChannelUnion::class.java,
                    ),
            )
        `when`(channel.id).thenReturn(id)
        `when`(channel.name).thenReturn(name)
        `when`(channel.type).thenReturn(ChannelType.TEXT)
        `when`(channel.guild).thenReturn(guild)
        doAnswer {
                starterMessageReads += id to it.getArgument<String>(0)
                throw InsufficientPermissionException(channel, Permission.MESSAGE_HISTORY)
            }
            .`when`(channel)
            .retrieveMessageById(anyString())
        guildChannels[id] = channel
        return channel
    }

    fun guildMention(id: String, channel: TextChannel): MessageReceivedEvent =
        event(id, channel, "<@999> hello")

    fun event(
        id: String,
        channel: MessageChannel,
        text: String,
    ): MessageReceivedEvent {
        val message = historyMessage(id, text)
        `when`(message.channel).thenReturn(channel as MessageChannelUnion)
        return MessageReceivedEvent(jda, 1, message)
    }

    fun registerStarterThread(thread: ThreadChannel, parent: TextChannel) {
        registerThread(thread, parent)
        starterThreads += parent.id to thread.id
    }

    fun thread(id: String): ThreadChannel {
        val channel =
            mock(
                ThreadChannel::class.java,
                withSettings().extraInterfaces(MessageChannelUnion::class.java),
            )
        `when`(channel.id).thenReturn(id)
        `when`(channel.type).thenReturn(ChannelType.GUILD_PUBLIC_THREAD)
        `when`(channel.guild).thenReturn(guild)
        return channel
    }

    fun createThread(
        parent: TextChannel,
        starterId: String,
        thread: ThreadChannel,
        beforeCreate: () -> Unit = {},
    ) {
        setThreadParent(thread, parent)
        val action = mock(ThreadChannelAction::class.java)
        `when`(action.complete()).thenAnswer {
            val key = parent.id to starterId
            threadCreationAttempts += key
            beforeCreate()
            if (!starterThreads.add(key)) {
                val error = ErrorResponse.THREAD_WITH_THIS_MESSAGE_ALREADY_EXISTS
                val response = mock(Response::class.java)
                val body = DataObject.empty().put("code", error.code).put("message", error.meaning)
                `when`(response.optObject()).thenReturn(Optional.of(body))
                throw ErrorResponseException.create(error, response)
            }
            createdThreads += key
            activeThreads[thread.id] = thread
            cachedThreads[thread.id] = thread
            thread
        }
        `when`(parent.createThreadChannel("Sidekick", starterId)).thenReturn(action)
    }

    fun registerThread(thread: ThreadChannel, parent: TextChannel) {
        setThreadParent(thread, parent)
        activeThreads[thread.id] = thread
        cachedThreads[thread.id] = thread
    }

    fun evictThread(id: String) {
        cachedThreads.remove(id)
    }

    fun removeThread(id: String) {
        activeThreads.remove(id)
        cachedThreads.remove(id)
    }

    private fun setThreadParent(thread: ThreadChannel, parent: TextChannel) {
        `when`(thread.parentChannel).thenReturn(parent as IThreadContainerUnion)
        `when`(thread.parentMessageChannel).thenReturn(parent as GuildMessageChannelUnion)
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
