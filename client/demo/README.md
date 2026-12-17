Greeter Application
----------

This Gradle module contains a demo Spine application deployed as App Engine 11
[service](../deployment/demo-appengine-11) and connected to Delivery Server through
the [client](../client) module.

The application exposes HTTP endpoints to ease the communication and avoid the need of 
a full-fledged UI.

Each node of the application [observes](../client#delivering-the-available-shards) the shards
that have undelivered messages, and delivers them. So the greetings accepted by a node that stopped
are said by another one.

The nodes keep their entities and pass their events in memory. So if several nodes run, the HTTP
request that another node serves gets no greeting in the response, and ends after 30 seconds.
