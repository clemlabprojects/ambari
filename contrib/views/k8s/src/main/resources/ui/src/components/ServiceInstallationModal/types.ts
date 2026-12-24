// Binding spec types (unchanged, just exported)
export type BindingSpecBase = { role?: string; field?: string; mountKey?: string; suffix?: string };

export type BindingTarget =
  | {
      path: string;                                         // dot path; [] means append to array
      kind?: 'volume' | 'mount';                            // for K8s shapes built from mount spec
      mountKey?: string;
      /**
       * On a list path (`x[]`), 'set' adds the value when the list does not hold it yet, since several targets build
       * one list (JVM options, KEDA triggers); 'replace' makes the value the whole list, for a list one form field
       * stands for (the ingress hostname): an upgrade starts from the deployed list, which holds the previous value.
       */
      op?: 'set' | 'merge' | 'replace';
      value?: any;
      from?: { type: 'mountPath'; mountKey: string; suffix?: string }
          // format 'labels': the form holds "key=value, key2=value2"; the target receives { key: value, ... }
          | { type: 'form'; field: string; suffix?: string; format?: 'labels' };
    };

export type BindingSpec = BindingSpecBase & { targets?: BindingTarget[] };
