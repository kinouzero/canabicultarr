using System;

namespace Canabicultarr.Prototype;

internal sealed class ReminderClock
{
    // Keep the earliest unchecked instant across overlapping edits and timer callbacks.
    public long? Next { get; private set; }
    private static readonly int[] RetrySeconds = [15, 30, 60];
    private int failures;
    public bool ReadFailed => failures > 0;

    public TimeSpan? RetryDelay()
    {
        if (failures >= RetrySeconds.Length) return null;
        return TimeSpan.FromSeconds(RetrySeconds[failures++]);
    }

    public long BeginRead(long now)
    {
        Next = Math.Min(Next ?? long.MaxValue, now + 1);
        return Next.Value;
    }

    public bool ShouldNotify(LocalResult agenda, long now)
    {
        failures = 0;
        Next = Array.Find(agenda.Data, task => task.DueAt > now)?.DueAt;
        // A full page of due tasks can hide a future deadline. Skip the entire due group.
        if (Next is null && agenda.HasNext) Next = now + 1;
        return agenda.Data.Length > 0 && agenda.Data[0].DueAt <= now;
    }

    public void Reset()
    {
        Next = null;
        failures = 0;
    }
}
