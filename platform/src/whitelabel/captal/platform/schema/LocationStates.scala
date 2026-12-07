package whitelabel.captal.platform.schema

/** How `locations.state` writes a location's state, [[whitelabel.captal.core.location.State]]. */
object LocationStates:
  val Created = "created"
  val Deployed = "deployed"
  val Paused = "paused"
  val Destroyed = "destroyed"
