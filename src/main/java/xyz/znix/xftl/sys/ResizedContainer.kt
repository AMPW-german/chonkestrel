package xyz.znix.xftl.sys

/**
 * [inner], but [width] by [height], for something drawn in a space of its
 * own, such as the ships, scaled up (see InGameState.getViewScale).
 */
class ResizedContainer(
    private val inner: GameContainer,
    override val width: Int,
    override val height: Int,
) : GameContainer by inner
