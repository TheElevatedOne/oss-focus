package android.util;

/** Stand-in for the unit tests. */
public final class Range<T extends Comparable<? super T>> {
    private final T mLower;
    private final T mUpper;

    public Range(T lower, T upper) {
        mLower = lower;
        mUpper = upper;
    }

    public T getLower() {
        return mLower;
    }

    public T getUpper() {
        return mUpper;
    }

    public boolean contains(T value) {
        return value.compareTo(mLower) >= 0 && value.compareTo(mUpper) <= 0;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Range)) return false;
        Range<?> r = (Range<?>) o;
        return mLower.equals(r.mLower) && mUpper.equals(r.mUpper);
    }

    @Override
    public int hashCode() {
        return mLower.hashCode() * 31 + mUpper.hashCode();
    }

    @Override
    public String toString() {
        return "[" + mLower + ", " + mUpper + "]";
    }
}
