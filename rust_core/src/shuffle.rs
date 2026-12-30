use rand::rngs::OsRng;
use rand::Rng;

/// Uniformly random Fisher-Yates shuffle backed by OS entropy (OsRng).
pub fn fisher_yates_osrng<T>(items: &mut [T]) {
    let len = items.len();
    if len <= 1 {
        return;
    }
    let mut rng = OsRng;
    for i in (1..len).rev() {
        let j = rng.gen_range(0..=i);
        items.swap(i, j);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn shuffle_preserves_all_elements_without_duplicates() {
        let mut items: Vec<i32> = (0..200).collect();
        fisher_yates_osrng(&mut items);
        assert_eq!(items.len(), 200);
        let unique: HashSet<i32> = items.iter().copied().collect();
        assert_eq!(unique.len(), 200);
    }

    #[test]
    fn shuffle_handles_empty_and_singleton() {
        let mut empty: Vec<i32> = vec![];
        fisher_yates_osrng(&mut empty);
        assert!(empty.is_empty());

        let mut one = vec![42];
        fisher_yates_osrng(&mut one);
        assert_eq!(one, vec![42]);
    }
}
