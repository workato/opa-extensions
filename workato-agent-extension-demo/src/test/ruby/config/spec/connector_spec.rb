# frozen_string_literal: true
#
# How to run this spec
# --------------------
# Whole suite, via Gradle — the matching JUnit test forks `bundle exec rspec`
# in this directory (uses the shared src/test/ruby/Gemfile):
#   ./gradlew :workato-agent-extension-demo:test \
#       --tests '*ConfigConnectorRspecTest'
#
# Narrow to one example — no Gradle wrapper for this, drop to the terminal:
#   cd src/test/ruby/config
#   bundle exec rspec                                       # whole file
#   bundle exec rspec -e 'returns both values'              # one example by description
#   bundle exec rspec spec/connector_spec.rb:20             # one example by file:line
#
# From IDEA with the JetBrains Ruby plugin (Ultimate / RubyMine):
#   right-click the gutter triangle on describe/it. Make sure the RSpec
#   run-config template points Working directory at src/test/ruby/config
#   (VCR resolves cassette paths from CWD).
#
# From IDEA Community (no Ruby plugin): right-click ConfigConnectorRspecTest
# in the Java package → Run. The JUnit runner forks `bundle exec rspec` and
# streams its output to the test console.

CONNECTOR_PATH = File.expand_path('../../../../main/ruby/config/connector.rb', __dir__).freeze

RSpec.describe 'onprem config connector' do
  let(:settings) { Workato::Connector::Sdk::Settings.from_default_file }
  let(:connector) { Workato::Connector::Sdk::Connector.from_file(CONNECTOR_PATH, settings) }

  describe 'actions.show' do
    it 'returns both parameters, each reached via two different access paths, and echoes the per-action note' do
      VCR.use_cassette('show_hello_victor') do
        output = connector.actions.show.execute(settings, 'note' => 'hello from the recipe')
        expect(output).to be_a(Hash)
        # Profile value (greeting=Hello in config.yml) reached two ways.
        expect(output['greetingFromProfileMap']).to eq('Hello')
        expect(output['greetingFromValue']).to eq('Hello')
        # Connection value (username=Victor in settings.yaml) reached two ways.
        expect(output['usernameFromConnectionMap']).to eq('Victor')
        expect(output['usernameFromValue']).to eq('Victor')
        # Per-action input echoed back by the agent.
        expect(output['note']).to eq('hello from the recipe')
        # Hash is lowercase hex SHA-256 of the connection payload.
        expect(output['connectionContentHash']).to match(/\A[0-9a-f]{64}\z/)
      end
    end
  end

  describe 'test' do
    it 'returns truthy when the username passes both the client (>5) and the server (>10) check' do
      long_enough = settings.merge('username' => 'LongEnoughUsername') # len 18
      VCR.use_cassette('check_ok') do
        result = connector.test(long_enough)
        expect(result).to be_truthy
        expect(result['ok']).to be(true)
        expect(result['usernameLength']).to eq(18)
      end
    end

    it 'rejects a plainly short username on the client (>5) before any HTTP call' do
      short = settings.merge('username' => 'abc')
      # No VCR cassette on purpose — if the connector reached the HTTP layer,
      # WebMock would raise NetConnectNotAllowedError instead of the readable
      # client-side message below, which is the regression we want to catch.
      expect { connector.test(short) }
        .to raise_error(/longer than 5 characters/)
    end

    it 'surfaces the agent error when the username passes the client (>5) but fails the server (>10)' do
      medium = settings.merge('username' => 'sixchar') # len 7 — slips past client, server rejects
      VCR.use_cassette('check_too_short_on_server') do
        # The agent returns HTTP 400 with {"error": "..."}; after_error_response
        # pulls the `error` field out of the JSON body and re-raises it.
        expect { connector.test(medium) }
          .to raise_error(/longer than 10 characters/)
      end
    end
  end
end
