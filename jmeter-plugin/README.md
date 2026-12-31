# PerfStation JMeter plugin

A JMeter Backend Listener that sends the samples of a running test to
[PerfStation](https://perfstation.com). It creates a test run, sends the samples in batches
during the test, and ends the test run. You do not need to upload a JTL file. The plugin can also
save the samples to a file and [upload it after the test](#send-the-results-after-the-test).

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

### With the settings window

1. Click the PerfStation icon in the toolbar, next to the Help icon. The settings are also in the menu
   **Options > PerfStation…**.
2. Enter the project and the environment. Both are required.
3. Enter the scenario, or select **Use the test plan name**. The scenario is then the name of the test
   plan at the start of each test. If you change the name of the test plan, the results go to a
   different scenario.
4. Enter the server address and the API token. To send the results
   [after the test](#send-the-results-after-the-test), you can leave them empty and use the settings of the CLI.
   If PerfStation has a self-signed certificate or a certificate from your own certificate authority, also select
   the PEM file in **CA certificate**. For the installation from the quick start guide, this is
   `local/tls/fullchain.pem`.
5. In **Send the results**, select **During the test** or **After the test, with the PerfStation CLI**,
   and click **OK**.
6. Save the test plan and start the test.

![The PerfStation settings in the JMeter window](docs/settings-window.png)

The plugin adds a Backend Listener with the name **PerfStation** to the test plan. With **Do not send**,
the plugin disables this listener, but does not delete it.

| Settings | Where the plugin saves them |
| --- | --- |
| Project, scenario, environment | In the test plan, as the user-defined variables `perfstation.project`, `perfstation.scenario` and `perfstation.environment`. |
| Server address, listener address, API token, CA certificate, CLI path | On this computer, in the file `user.properties` in the `bin` directory of JMeter. They are not in the test plan. |

- The CLI path is the name or the full path of the PerfStation CLI. It is necessary to send the results
  after the test, and to analyze them in the Feather Wand plugin. The JMeter property is
  `perfstation.cliPath`, and other plugins can read it.
- The token in `user.properties` is plain text. On a computer that other people use, leave the field
  empty, and use the environment variable `PERFSTATION_API_TOKEN`.
- JMeter uses the same settings without a window. A JMeter property from the
  [command line](#command-line) has priority over the test plan.
- The listener address is the address of the PerfStation service that receives the samples during the
  test. Enter it only if it is different from the server address, for example `http://localhost:6000`.
- The version of the system under test, the note and the batch size are not in the window. Set them in
  the Backend Listener **PerfStation** of the test plan, or on the command line.
- If the test plan already has a PerfStation listener, the plugin uses it. The address, the token and
  the certificate of that listener stay in the listener. Values with an expression, for example
  `${__P(environment,staging)}`, do not change: edit them in the listener.
- If the server address is in the listener, the plugin saves the listener address, the token and the
  certificate there too, because the settings in `user.properties` can be for a different server. The
  token is then plain text in the test plan. To prevent this, leave the field empty, and use the
  environment variable `PERFSTATION_API_TOKEN`.
- You can enter a JMeter property as the project, the scenario or the environment, for example
  `${__P(environment)}`. A variable of the test plan, for example `${host}`, is not possible: JMeter does
  not replace it there.
- The plugin saves only the fields that you change. Thus a value from the command line does not go to
  `user.properties`.

### With a Backend Listener

1. Put the API token in an environment variable, and start JMeter from the same terminal:

   ```sh
   export PERFSTATION_API_TOKEN='your-token-from-a-secure-secret-store'
   ```

2. Add **Listener > Backend Listener** to the test plan. Use only one PerfStation listener for each test.
   Give it a name that no other Backend Listener of the test plan has, for example **PerfStation**.
3. In **Backend Listener implementation**, select
   `com.perfstation.jmeter.PerfStationBackendListenerClient`.
4. Set the parameters and start the test.

![The PerfStation Backend Listener in the JMeter window](docs/jmeter-window.png)

The name is important, because JMeter uses only the first of the Backend Listeners with the same name
and gives it the samples of all of them:

- If the PerfStation listener is the first, PerfStation gets each sample more than one time. The console
  and `jmeter.log` then show a warning.
- If the other listener is the first, for example a Graphite listener, PerfStation gets nothing. The
  plugin cannot show a warning, because JMeter does not start it.

The address of the test run is in `jmeter.log`. At the end of the test, JMeter also writes it to
the console, together with the number of stored samples:

```text
PerfStation: 50000 samples: 50000 stored, 0 not stored, 0 unknown. https://perfstation.example.com/project/shop/scenario/checkout/item/…
```

In the JMeter window, the plugin also shows a message when the test did not start or when
PerfStation did not store all samples.

### Send the results after the test

Use this when the computer cannot connect to PerfStation during the test, or when you do not want
network traffic to PerfStation during the test. It needs the
[PerfStation CLI](https://perfstation.com/docs/cli-and-automation) on the computer that runs JMeter. In
a distributed test, this is the controller.

1. During the test, the plugin writes the samples to its own CSV file in the directory for temporary
   files. It does not use the files of other listeners, because they can have different columns or the
   samples of older tests.
2. At the end of the test, the plugin starts `perfstation publish` with this file, and waits until the
   upload ends. It does not wait for the analysis.
3. After the upload, the plugin deletes the file. If the upload fails, the file stays. The console,
   `jmeter.log` and a message in the JMeter window then show its path and the command to upload it.
   Upload or copy the file soon, because the operating system can delete temporary files.

There are two cases without a command:

- The plugin could not write all samples, for example because the disk is full. The plugin does not
  upload the file, because it is not complete. The message shows its path.
- The test has no samples. The plugin deletes the file and does not create a test run.

The server address and the API token can be empty in the settings:

- Without an address, the CLI uses its own address, for example from `perfstation config set-url`.
- Without a token, the plugin uses the environment variable `PERFSTATION_API_TOKEN`, and then
  `PERFSTATION_CLI_API_TOKEN`. The CLI does not save a token. Start JMeter from a terminal that has the
  variable.

Before the test, the plugin examines the settings with `perfstation publish --dry-run`. The test does not
start if the CLI does not start, if it has no address, if the file of the CA certificate has no valid
certificate, or if the CLI does not accept a value, for example a note that is too long. This does not
connect to PerfStation, so the plugin finds a wrong token or a missing scenario only after the test.

If somebody stops the JMeter process during the test, the plugin does not upload the file, but keeps it.
If somebody stops the process during the upload, the plugin waits 4 seconds and then stops the upload.
Ctrl+C in a terminal stops the upload immediately, because the terminal also stops the CLI. In both cases,
the plugin keeps the file and shows the command. PerfStation possibly has the test run already, but the
command does not create a second one.

### Command line

Each [parameter](#parameters) is also a JMeter property. Thus the same test plan can run with other
values, for example in a pipeline:

```sh
export PERFSTATION_API_TOKEN='your-token-from-a-secure-secret-store'
jmeter -n -t checkout.jmx \
  -Jperfstation.environment=nightly \
  -Jperfstation.sut.version="$SUT_COMMIT" \
  -Jperfstation.send=after-test
```

This needs an enabled PerfStation listener in the test plan. If somebody typed a value in the listener,
that value has priority over the property.

## Parameters

| Parameter | Required | Description |
| --- | --- | --- |
| `perfstation.url` | Yes, except with `after-test` | The address of PerfStation, for example `https://perfstation.example.com`. It must not have a user name or a password. |
| `perfstation.project` | Yes | The name of an existing project. |
| `perfstation.scenario` | No | The name of an existing scenario. Without it, the plugin uses the name of the test plan, but not the default name **Test Plan**. |
| `perfstation.environment` | Yes | The test environment, for example `staging`. |
| `perfstation.api.token` | No | The API token. Use the environment variable `PERFSTATION_API_TOKEN` instead: JMeter saves this parameter in the test plan. |
| `perfstation.send` | No | `during-test` or `after-test`. The default is `during-test`. |
| `perfstation.sut.version` | No | The version of the system under test. |
| `perfstation.note` | No | A note for the test run, at most 150 characters. |
| `perfstation.ca.cert` | No | A PEM file with the CA or the self-signed certificate of PerfStation. Without it, the plugin uses the trust store of Java. |
| `perfstation.listener.url` | No | The address of the PerfStation listener, if it is different from `perfstation.url`. |
| `perfstation.batch.size` | No | The number of samples in one request, from 1 to 500. The default is 500. |

For an empty parameter, the plugin uses the JMeter property with the same name, for example
`perfstation.environment`. There is one exception: if the listener has its own server address, and it is
different from the property `perfstation.url`, the plugin does not use the properties
`perfstation.api.token`, `perfstation.ca.cert` and `perfstation.listener.url`. They are possibly for a
different server. `jmeter.log` then has a warning.

You can use JMeter properties in the values, for example `${__P(environment,staging)}`. Do not give
the API token with `-J`: JMeter writes these properties to `jmeter.log`.

For the installation from the quick start guide, set `perfstation.ca.cert` to the path of
`local/tls/fullchain.pem`.

## What the plugin sends

The plugin sends one sample for each sampler and for each transaction. It does not send the sub-results
of a sampler, for example redirects, and no response data, headers or URLs. From the URL, it sends
only the host name.

- With **Transaction Controllers**, the two ways to send the results give different numbers. In an
  uploaded file, PerfStation can find the requests of a transaction, and then counts only the requests in
  the numbers of the full test run. For results that the plugin sends during the test, it counts the
  transactions and their requests together.
- With **Generate parent sample** in a Transaction Controller, JMeter gives the plugin only the
  transaction, and the requests are its sub-results. After the test, the plugin uploads the transaction
  and its requests. During the test, it sends only the transaction.
- PerfStation cannot store a number above 2,147,483,647. The plugin omits such a value.
- The plugin shortens a response message and an assertion message to 4,096 characters.
- PerfStation cannot store a sample without a label. The plugin counts it as not stored.
- In a distributed test, the generator name is the address of the remote engine from `-R` or
  `remote_hosts`, for example `10.0.0.5:1099`. Write a host name with its port, for example
  `agent-1:1099`: without the port, the plugin cannot find it in the thread name.

Do not also upload the JTL file of the same test: PerfStation then has two test runs.

## The last test run

At the end of a test, the plugin sets these JMeter properties. Other plugins and scripts in the same
JMeter process can use them, for example to show the result.

| Property | Value |
| --- | --- |
| `perfstation.last.run.id` | The ID of the test run. |
| `perfstation.last.run.project` | The project of the test run. |
| `perfstation.last.run.scenario` | The scenario of the test run. |
| `perfstation.last.run.server.url` | The address of the PerfStation server that has the test run. |
| `perfstation.last.run.test.start` | The value of the JMeter property `TESTSTART.MS` for this test. |

The plugin removes the properties at the start of a test with a PerfStation listener. A test without
the listener does not change them. Thus compare `perfstation.last.run.test.start` with `TESTSTART.MS`:
if the values are different, the test run is not from the last test.

## Errors

This section is about results that the plugin sends during the test.

**At the start.** If the plugin cannot create a test run, the plugin stops the test before the first
sample. The reason is in the console and in `jmeter.log`, and the JMeter window shows a message. JMeter
ends its other listeners in the usual way, so their result files have no samples. Its exit code is 0 in
this case.

A distributed test continues without a test run, because JMeter cannot stop it at this point: the
controller would wait for the remote engines without end. The console shows this at the start and at
the end, and the JMeter window shows it at the start. You can upload the JTL file of this test.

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
| HTTP 200 or a different 2xx, but not 201: the answer is not from PerfStation, for example the maintenance page of a proxy | Counts the samples as not stored. Then waits until the listener is available. |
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

If PerfStation creates the test run at this time, the plugin waits at most 8 seconds for the answer, and
then ends the test run as `incomplete`. Without an answer, the console shows that a test run without
samples possibly stays in progress. If the plugin did not send the request yet, for example because it
cannot connect to PerfStation, there is no test run, and the plugin does not wait.

If PerfStation does not confirm the end of the test run in time, the console shows that the test run
possibly stays in progress.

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
