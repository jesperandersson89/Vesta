using Vesta;

namespace VestaClient.Tests;

public class SequenceTranslatorTests
{
    private const string Channel = "app/log";
    private static readonly Uri Home = new("wss://home.example/ws");
    private static readonly Uri Away = new("wss://away.example/ws");

    [Fact]
    public void Enter_RolledBackRelayWithTheSameEpoch_NumbersItsEventsAfterTheOldOnes()
    {
        SequenceTranslator translator = Seen(Home, "e1", 100);

        Enter(translator, Home, "e1", latest: 80);

        Assert.Equal(101, translator.ToLocal(Channel, 1));
        Assert.Equal(181, translator.ToLocal(Channel, 81));
        (Dictionary<string, long> _, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) = Hello(translator, Home, 181);
        Assert.Equal(81, positions!["e1"][Channel]);
    }

    [Fact]
    public void ForHello_PositionsSavedBeforeTimelinesExisted_AreSentUnchanged()
    {
        SequenceTranslator translator = new();

        (Dictionary<string, long> last, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) = Hello(translator, Home, 100);

        Assert.Equal(100, last[Channel]);
        Assert.Null(positions);
    }

    [Fact]
    public void ForHello_RelaysWithoutAnEpoch_AreToldApartByUrl()
    {
        SequenceTranslator translator = Seen(Home, epoch: null, 100);
        Hello(translator, Away, 100);
        Enter(translator, Away, epoch: null, latest: null);
        Assert.Equal(101, translator.ToLocal(Channel, 1));

        Assert.Equal(1, Hello(translator, Away, 101).LastSequences[Channel]);
        Assert.Equal(100, Hello(translator, Home, 101).LastSequences[Channel]);
        Assert.Equal(0, Hello(translator, new Uri("wss://third.example/ws"), 101).LastSequences[Channel]);
    }

    [Fact]
    public void Enter_RelayUpgradedToAnnounceItsEpoch_KeepsThePosition()
    {
        SequenceTranslator translator = Seen(Home, epoch: null, 100);

        Assert.Equal(100, Hello(translator, Home, 100).LastSequences[Channel]);
        Enter(translator, Home, "e1", latest: 103);

        Assert.Equal(101, translator.ToLocal(Channel, 101));
        Assert.Equal(new TimelineSegment("e1", 0, 0), Assert.Single(Segments(translator)));
    }

    [Fact]
    public void Enter_SameRelayUnderAnotherUrl_KeepsThePosition()
    {
        SequenceTranslator translator = Seen(Home, "e1", 100);

        Assert.Equal(100, Hello(translator, Away, 100).Positions!["e1"][Channel]);
        Enter(translator, Away, "e1", latest: 101);

        Assert.Equal(101, translator.ToLocal(Channel, 101));
    }

    [Fact]
    public void Enter_FlappingBetweenRelaysWithoutNewEvents_DoesNotGrowTheTimeline()
    {
        SequenceTranslator translator = Seen(Home, "e1", 100);

        for (int i = 0; i < 5; i++)
        {
            Enter(translator, Away, "e2", latest: 0);
            Enter(translator, Home, "e1", latest: 100);
        }

        Assert.Single(Segments(translator));
    }

    [Fact]
    public void ToRelay_RangeSpanningSeveralVisits_CoversEveryVisitToTheCurrentRelay()
    {
        SequenceTranslator translator = Seen(Home, "e1", 10);
        Enter(translator, Away, "e2", latest: 0);
        translator.ToLocal(Channel, 5);
        Enter(translator, Home, "e1", latest: 12);

        Assert.Equal(16, translator.ToLocal(Channel, 11));
        Assert.Equal(4, translator.ToLocal(Channel, 4));
        Assert.Equal(4, translator.ToRelayFrom(Channel, 4));
        Assert.Equal(11, translator.ToRelayFrom(Channel, 12));
        Assert.Equal(12, translator.ToRelayFrom(Channel, 17));
        Assert.Equal(10, translator.ToRelayThrough(Channel, 13));
    }

    private static SequenceTranslator Seen(Uri relay, string? epoch, long sequence)
    {
        SequenceTranslator translator = new();
        Enter(translator, relay, epoch, latest: null);
        translator.ToLocal(Channel, sequence);
        return translator;
    }

    private static void Enter(SequenceTranslator translator, Uri relay, string? epoch, long? latest)
        => translator.Enter(relay, epoch, [Channel],
            latest is long value ? new Dictionary<string, long> { [Channel] = value } : null);

    private static (Dictionary<string, long> LastSequences, Dictionary<string, IReadOnlyDictionary<string, long>>? Positions)
        Hello(SequenceTranslator translator, Uri relay, long local)
        => translator.ForHello(relay, new Dictionary<string, long> { [Channel] = local });

    private static IReadOnlyList<TimelineSegment> Segments(SequenceTranslator translator)
        => Assert.Single(translator.TakeChanges()).Value;
}
