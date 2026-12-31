package es.xan.servantv3

import es.xan.servantv3.api.AgentState
import es.xan.servantv3.api.AgentInput
import es.xan.servantv3.api.AgentTransition
import es.xan.servantv3.api.ServantContext
import es.xan.servantv3.api.Then
import es.xan.servantv3.api.When
import es.xan.servantv3.messages.UpdateState
import es.xan.servantv3.modes.SecurityModeVerticle
import io.vertx.core.Vertx
import io.vertx.ext.unit.TestContext
import io.vertx.ext.unit.junit.VertxUnitRunner
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A verticle driven by registerStateMachine(...) used to never reply to the Action that
 * triggered a transition: processInStateMachine ran the transition and returned, so a caller
 * expecting a reply (a chat command, say) just sat out the event bus's 30s default send
 * timeout, surfacing a generic "something weird happened" even when the transition itself
 * succeeded. Covers both halves of the fix: SecurityModeVerticle (a real production state
 * machine, none of whose transitions reply themselves) gets the automatic OK fallback, and the
 * throwaway verticle below proves a transition CAN reply with its own payload instead.
 */
@RunWith(VertxUnitRunner::class)
class AbstractServantVerticleStateMachineReplyTest {

    private lateinit var vertx: Vertx

    @Before
    fun before() {
        vertx = Vertx.vertx()
    }

    @After
    fun after() {
        vertx.close()
    }

    @Test
    fun securityModeVerticle_repliesToChangeStatusInsteadOfTimingOut(context: TestContext) {
        val async = context.async()
        val verticle = SecurityModeVerticle()

        vertx.deployVerticle(verticle, context.asyncAssertSuccess {
            verticle.publishAction(SecurityModeVerticle.Actions.CHANGE_STATUS, UpdateState("on")) { reply ->
                context.assertTrue(reply.succeeded(), "expected a reply instead of a send timeout")
                context.assertTrue(MessageUtils.isOk(reply.result()))
                async.complete()
            }
        })
    }

    // Only exists to prove a Then can reply with its own payload - no production verticle does
    // this yet.
    class ManualReplyVerticle : AbstractServantVerticle("manualreply.verticle") {
        init {
            supportedActions(Actions::class.java)
            registerStateMachine(States.ONLY)
        }

        enum class Actions(private val clazz: Class<*>?) : Action {
            SAY_HELLO(null),
            ;
            override fun getPayloadClass(): Class<*>? = clazz
        }

        enum class States : AgentState<AgentInput> {
            ONLY {
                override fun trans(v: ServantContext<AgentInput>): Array<AgentTransition<AgentInput, AgentState<AgentInput>>> {
                    return arrayOf(
                        AgentTransition(
                            When { _, input -> Actions.SAY_HELLO == input.operation },
                            Then { _, input ->
                                val builder = MessageBuilder.createReply()
                                builder.setOk()
                                builder.setMessage("hello")
                                input.reply(builder)
                                ONLY
                            }
                        )
                    )
                }
            }
        }
    }

    @Test
    fun aTransitionThatRepliesItself_usesItsOwnPayloadInsteadOfTheAutomaticOk(context: TestContext) {
        val async = context.async()
        val verticle = ManualReplyVerticle()

        vertx.deployVerticle(verticle, context.asyncAssertSuccess {
            verticle.publishAction(ManualReplyVerticle.Actions.SAY_HELLO) { reply ->
                context.assertTrue(reply.succeeded())
                context.assertTrue(MessageUtils.hasMessage(reply.result()))
                context.assertEquals("hello", MessageUtils.getMessage(reply.result()))
                async.complete()
            }
        })
    }
}
