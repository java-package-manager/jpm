---
"jpm": patch
---

`jpm check` no longer reports a dependency as unused when another dependency needs it and nothing else brings it in, and names the package to depend on when an unused dependency is the only one bringing in something that is needed (such as slf4j-api through slf4j-simple)
