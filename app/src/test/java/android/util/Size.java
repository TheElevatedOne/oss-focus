package android.util;

/** Stand-in for the unit tests: the planner only needs a width and a height. */
public final class Size {
    private final int mWidth;
    private final int mHeight;

    public Size(int width, int height) {
        mWidth = width;
        mHeight = height;
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Size)) return false;
        Size s = (Size) o;
        return mWidth == s.mWidth && mHeight == s.mHeight;
    }

    @Override
    public int hashCode() {
        return mHeight ^ ((mWidth << 16) | (mWidth >>> 16));
    }

    @Override
    public String toString() {
        return mWidth + "x" + mHeight;
    }
}
