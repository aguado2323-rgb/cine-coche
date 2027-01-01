package com.varina.cinecoche;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

final class Transfer {
    static boolean valid(String name,long size,Set<String> extensions) {
        if (name == null || name.startsWith(".") || name.length()>120 || size<=0 || size>8L*1024*1024*1024) return false;
        int dot=name.lastIndexOf('.');
        return dot>0 && name.indexOf('/')<0 && name.indexOf('\\')<0 && !name.chars().anyMatch(Character::isISOControl)
            && extensions.contains(name.substring(dot+1).toLowerCase(Locale.ROOT));
    }
    static void copy(InputStream in,OutputStream out,long remaining,BooleanSupplier closed) throws IOException {
        byte[] buffer=new byte[65536];
        while(remaining>0){
            if(closed.getAsBoolean()) throw new InterruptedIOException();
            int n=in.read(buffer,0,(int)Math.min(buffer.length,remaining));
            if(n<0) throw new EOFException();
            out.write(buffer,0,n);
            remaining-=n;
        }
    }
}
