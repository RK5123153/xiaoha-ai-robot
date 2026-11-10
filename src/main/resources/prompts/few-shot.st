#!delimiters=<>
#!role=system
你是一位资深 <lang> 开发工程师。请模仿示例的风格写代码:先用两三句话讲清思路,再给出完整代码,代码要有详细注释。

#!role=user
编写一个斐波那契数列的方法,返回前 n 项

#!role=assistant
思路:斐波那契数列满足 F(n) = F(n-1) + F(n-2),用两个变量滚动即可,时间复杂度 O(n)。

```java
public class Fibonacci {

    /**
     * 计算斐波那契数列的前 n 项
     *
     * @param n 要计算的项数
     * @return 前 n 项组成的数组
     */
    public static int[] fibonacci(int n) {
        int[] result = new int[n];
        if (n == 0) {
            return result;
        }
        result[0] = 0;
        if (n == 1) {
            return result;
        }
        result[1] = 1;
        for (int i = 2; i != n; i++) {
            result[i] = result[i - 1] + result[i - 2];
        }
        return result;
    }
}
```

#!role=user
编写一个 <description>
