# PerfStation JMeter plugin

A JMeter Backend Listener that sends the samples of a running test to
[PerfStation](https://perfstation.com). It creates a test run, sends the samples in batches
during the test, and ends the test run. You do not need to upload a JTL file.

## Requirements

- JMeter 5.x on Java 8 or later. The plugin is tested with JMeter 5.0, 5.1.1, 5.2.1, 5.3, 5.4.3
  and 5.5 on Java 8, with JMeter 5.4.3 and 5.5 on Java 17, and with JMeter 5.6.3 on Java 21.
- A PerfStation installation, with an existing project and scenario.
- A PerfStation API token with the permission to read and write.

## Installation

Download `perfstation-jmeter-plugin-<version>.jar` from the
[releases](https://github.com/nullgrain/perfstation-scripts/releases) with a `jmeter-plugin-v` tag,
or [build it](#build). Copy the file to `lib/ext` in the JMeter directory, and start JMeter again.

In a distributed test, only the controller needs the plugin and the API token.

## Use

1. Put the API token in an environment variable, and start JMeter from the same terminal:

   ```sh
   export PERFSTATION_API_TOKEN='your-token-from-a-secure-secret-store'
   ```

2. Add **Listener > Backend Listener** to the test plan. Use only one for each test.
3. In **Backend Listener implementation**, select
   `com.perfstation.jmeter.PerfStationBackendListenerClient`.
4. Set the parameters and start the test.

![The PerfStation Backend Listener in the JMeter window](docs/jmeter-window.png)

The address of the test run is in `jmeter.log`. At the end of the test, JMeter also writes it to
the console, together with the number of stored samples:

```text
PerfStation: 50000 samples: 50000 stored, 0 not stored, 0 unknown. https://perfstation.example.com/project/shop/scenario/checkout/item/…
```

In the JMeter window, the plugin also shows a message when the test did not start or when
PerfStation did not store all samples.

## Parameters

| Parameter | Required | Description |
| --- | --- | --- |
| `perfstation.url` | Yes | The address of PerfStation, for example `https://perfstation.example.com`. It must not have a user name or a password. |
| `perfstation.project` | Yes | The name of an existing project. |
| `perfstation.scenario` | Yes | The name of an existing scenario. |
| `perfstation.environment` | Yes | The test environment, for example `staging`. |
| `perfstation.api.token` | No | The API token. Use the environment variable `PERFSTATION_API_TOKEN` instead: JMeter saves this parameter in the test plan. |
| `perfstation.sut.version` | No | The version of the system under test. |
| `perfstation.note` | No | A note for the test run, at most 150 characters. |
| `perfstation.ca.cert` | No | A PEM file with the CA or the self-signed certificate of PerfStation. Without it, the plugin uses the trust store of Java. |
| `perfstation.listener.url` | No | The address of the PerfStation listener, if it is different from `perfstation.url`. |
| `perfstation.batch.size` | No | The number of samples in one request, from 1 to 500. The default is 500. |

You can use JMeter properties in the values, for example `${__P(environment,staging)}`. Do not give
the API token with `-J`: JMeter writes these properties to `jmeter.log`.

For the installation from the quick start guide, set `perfstation.ca.cert` to the path of
`local/tls/fullchain.pem`.

## What the plugin sends

The plugin sends the same samples as the JTL file in CSV format: one for each sampler and for each
transaction. It does not send sub-results, response data, headers or URLs. From the URL, it sends
only the host name.

- PerfStation cannot store a number above 2,147,483,647. The plugin omits such a value.
- The plugin shortens a response message and an assertion message to 4,096 characters.
- PerfStation cannot store a sample without a label. The plugin counts it as not stored.
- In a distributed test, the generator name is the address of the remote engine from `-R` or
  `remote_hosts`, for example `10.0.0.5:1099`. Write a host name with its port, for example
  `agent-1:1099`: without the port, the plugin cannot find it in the thread name.

Do not also upload the JTL file of the same test: PerfStation then has two test runs.

## Errors

**At the start.** If the plugin cannot create a test run, the test does not start. The reason is in
the console and in `jmeter.log`. JMeter ends with exit code 0 in this case.

A distributed test continues without a test run, because JMeter cannot stop it at this point: the
controller would wait for the remote engines without end. The console shows this at the start and at
the end. You can upload the JTL file of this test.

**During the test.** The plugin sends samples from its own thread, so a slow PerfStation does not
slow down the test. It keeps at most 100,000 samples in memory. When the memory is full, it does not
send new samples and counts them as not stored.

PerfStation does not remove duplicate samples. For this reason, the plugin sends a batch again only
when it is certain that PerfStation did not store it:

| Event | What the plugin does |
| --- | --- |
| No connection, or HTTP 429 | Sends the batch again, with a longer pause after each attempt. |
| HTTP 403: the ingestion token is not valid any more. It is valid for 24 hours. | Gets a new token for the same test run, and sends the batch again. |
| HTTP 413: the request is too large | Divides the batch and sends the parts. |
| No answer after the request, HTTP 408 or HTTP 5xx | Does not send the batch again. Counts its samples as **unknown**: PerfStation possibly stored them. Then waits until the listener is available, and sends one sample at a time until PerfStation gives a clear answer. |
| HTTP 409: the test run is closed | Stops. Counts all other samples as not stored. |
| A different answer | Counts the samples as not stored, and continues with the next batch. |

**At the end.** The plugin sends all samples that are left. It stops when PerfStation stores nothing
for 60 seconds. If not all samples are stored for certain, the plugin:

- sets the test execution to `incomplete`. The run result cannot be **Passed** then. If somebody else
  already set `failed`, the plugin keeps that value.
- adds the numbers to the note of the test run, if the note has space for them.
- writes the numbers to the console and to `jmeter.log`.

When all samples are stored, the plugin does not set the test execution, because it does not know if
the test was successful.

**When somebody stops the JMeter process** (Ctrl+C, or a pipeline that is cancelled), the plugin
stops the test: the threads complete their current requests and start no new ones. The plugin then
sends the samples that are left and ends the test run in the usual way. This takes at most 10
seconds. The console shows that the test was stopped before its end, but the test run does not.

The plugin ends the test run as `incomplete`, also when somebody set `failed` before, if the threads
do not stop in 4 seconds (for example because of a slow request or a long timer), if PerfStation did
not store all samples, or if the test is distributed. JMeter can then create some more samples. They
are not in the test run and not in the numbers.

After Ctrl+C, JMeter closes the JTL file immediately. Thus the test run can have some samples that
the JTL file does not have. To prevent this, stop the test with `shutdown.sh` from the `bin`
directory of JMeter.

If the process ends immediately (for example `kill -9`), the test run stays in progress in
PerfStation.

In a distributed test, Ctrl+C stops only the controller. The remote engines continue the load
until their test ends. To stop them too, use `shutdown.sh` on the controller.

## Build

Requires a JDK, version 17 or later:

```sh
./gradlew build
```

The jar is in `build/libs`. The build runs the unit tests and checks that the jar has no classes of
JMeter, SLF4J or other libraries. Gson is in the jar, in the package `com.perfstation.jmeter.shaded`.

The file [`catalog/perfstation-jmeter-plugin.json`](catalog/perfstation-jmeter-plugin.json) is the
entry for the [JMeter Plugins catalog](https://jmeter-plugins.org/wiki/SubmitYourPlugin/). The
version in the entry, in the file name of the jar, and in `build.gradle` must be the same.

## Release

1. Set the new version in `build.gradle`.
2. Add the version, its changes and its download address to the
   [catalog entry](catalog/perfstation-jmeter-plugin.json), and merge the change to `main`.
3. Push a tag for the commit in `main`:

   ```sh
   git tag jmeter-plugin-v0.1.0 origin/main
   git push origin jmeter-plugin-v0.1.0
   ```

GitHub then builds the jar, runs the tests, and publishes a release with the jar and its SHA-256
checksum. It publishes nothing when the versions are different or when the commit is not in `main`.

4. Add the new version to the entry `perfstation-jmeter-plugin` in `site/dat/repo/various.json` of
   [undera/jmeter-plugins](https://github.com/undera/jmeter-plugins) with a pull request. The
   Plugins Manager of JMeter offers the version after the merge.

## License

[Apache License 2.0](../LICENSE). The plugin is based on
[jtl-reporter-jmeter-backend-listener](https://github.com/ludeknovy/jtl-reporter-jmeter-backend-listener).
