@dispatch
Feature: The access point sends its guests where its location says
  UniFi sends a phone that joins the venue's WiFi to the external portal server, the load
  balancer's address, with the access point's MAC. The backoffice keeps a rule there for each access
  point, written as its location is deployed, paused, resumed or destroyed and as its access points
  change. Every feature's guests arrive through their location's rule; these are the other answers
  it gives. Any number of locations can be configured with one access point, and the one deployed
  took it: another is deployed through it only once that one lets it go.

  Scenario: An access point with an address of its own sends its guests there
    Given a deployed location "outlet" whose access point sends its guests to "https://venue.example/landing?src=wifi"
    When a phone joins through the access point of "outlet"
    Then the load balancer sends it to "https://venue.example/landing?src=wifi"

  Scenario: An access point no location has turns its guests away
    When a phone joins through the access point "02:00:00:00:00:01", which no location has
    Then the load balancer answers 404

  Scenario: Two locations configured with one access point: the one deployed takes its guests
    Given a deployed location "taker" and a location "waiter" configured with its access point
    When the operator tries to deploy "waiter"
    Then the deploy is refused, since "taker" took the access point
    When the operator pauses "taker"
    And the operator deploys "waiter"
    And a phone joins through the access point of "taker"
    Then the load balancer sends it to the portal of "waiter"

  # The backoffice takes access points one change at a time, under a lock in Redis held from the
  # command reading them free to the commit writing them taken.
  Scenario: A deploy while another change takes access points is refused, and starts nothing
    Given a location "held" configured with an access point of its own
    And another change is taking access points
    When the operator tries to deploy "held"
    Then the deploy is refused, since another change is taking access points
    And "held" has started no run
    And the other change lets the access points go

  Scenario: Two locations configured with one access point, deployed at once: only one takes it
    Given a location "first" and a location "second" configured with its access point, neither deployed
    When the operator deploys "first" and "second" at the same time
    Then one of them is deploying and the other was refused
    And once its deploy has run, a phone joining through the access point of "first" is sent to its portal
