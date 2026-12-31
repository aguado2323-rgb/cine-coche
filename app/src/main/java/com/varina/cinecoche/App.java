package com.varina.cinecoche;

import android.app.Application;

public class App extends Application {
    static Core core;

    @Override public void onCreate() {
        super.onCreate();
        core = new Core(this);
    }
}
