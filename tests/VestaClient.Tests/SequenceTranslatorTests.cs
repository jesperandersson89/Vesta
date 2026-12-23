using Vesta;

namespace VestaClient.Tests;

public class SequenceTranslatorTests
{
    private const string Channel = "app/log";

    [Fact]
    public void Enter_RolledBackRelayWithTheSameEpoch_NumbersItsEventsAfterTheOldOnes()
    {
        SequenceTranslator translator = Seen("e1", 100);

        Enter(translator, "e1", latest: 80);

        Assert.Equal(101, translator.ToLocal(Channel, 1));
        Assert.Equal(181, translator.ToLocal(Channel, 81));
        (Dictionary<string, long> _, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) = Hello(translator, 181);
        Assert.Equal(81, positions!["e1"][Channel]);
    }

    [Fact]
    public void ForHello_PositionTheAppKeptItself_IsSentWithoutAnEpoch()
    {
        SequenceTranslator translator = new();

        (Dictionary<string, long> last, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) = Hello(translator, 100);

        Assert.Equal(100, last[Channel]);
        Assert.Null(positions);
    }

    [Fact]
    public void ForHello_PositionWithAKnownEpoch_IsNotOfferedToOtherRelays()
    {
        SequenceTranslator translator = Seen("e1", 100);

        (Dictionary<string, long> last, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) = Hello(translator, 100);

        Assert.Equal(0, last[Channel]);
        Assert.Equal(100, positions!["e1"][Channel]);
    }

    [Fact]
    public void Enter_FlappingBetweenRelaysWithoutNewEvents_DoesNotGrowTheTimeline()
    {
        SequenceTranslator translator = Seen("e1", 100);

        for (int i = 0; i < 5; i++)
        {
            Enter(translator, "e2", latest: 0);
            Enter(translator, "e1", latest: 100);
        }

        Assert.Single(Segments(translator));
    }

    [Fact]
    public void ToRelay_RangeSpanningSeveralVisits_CoversEveryVisitToTheCurrentRelay()
    {
        SequenceTranslator translator = Seen("e1", 10);
        Enter(translator, "e2", latest: 0);
        translator.ToLocal(Channel, 5);
        Enter(translator, "e1", latest: 12);

        Assert.Equal(16, translator.ToLocal(Channel, 11));
        Assert.Equal(4, translator.ToLocal(Channel, 4));
        Assert.Equal(4, translator.ToRelayFrom(Channel, 4));
        Assert.Equal(11, translator.ToRelayFrom(Channel, 12));
        Assert.Equal(12, translator.ToRelayFrom(Channel, 17));
        Assert.Equal(10, translator.ToRelayThrough(Channel, 13));
    }

    private static SequenceTranslator Seen(string epoch, long sequence)
    {
        SequenceTranslator translator = new();
        Enter(translator, epoch, latest: null);
        translator.ToLocal(Channel, sequence);
        return translator;
    }

    private static void Enter(SequenceTranslator translator, string epoch, long? latest)
        => translator.Enter(epoch, [Channel],
            latest is long value ? new Dictionary<string, long> { [Channel] = value } : new Dictionary<string, long>(), []);

    private static (Dictionary<string, long> LastSequences, Dictionary<string, IReadOnlyDictionary<string, long>>? Positions)
        Hello(SequenceTranslator translator, long local)
        => translator.ForHello(new Dictionary<string, long> { [Channel] = local });

    private static IReadOnlyList<TimelineSegment> Segments(SequenceTranslator translator)
        => Assert.Single(translator.TakeChanges()).Value;
}
