package com.sangiorgisrl.screenlink.agent

/** A protocol/setup failure with a message safe to show to the user. */
class AgentException(message: String, cause: Throwable? = null) : Exception(message, cause)
